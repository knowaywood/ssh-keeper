use std::env;
use std::fs;
use std::path::PathBuf;

use chrono::Utc;
use serde::{Deserialize, Serialize};
use ssh_keeper_core::launcher::{launch_in_terminal, launch_in_vscode, test_tcp_connection};
use ssh_keeper_core::ssh_config::{
    default_ssh_config_path, parse_ssh_config_hosts, sync_ssh_config,
};
use ssh_keeper_core::vscode::{
    bind_vscode_ssh, default_vscode_settings_path, get_vscode_ssh_path, unbind_vscode_ssh,
};
use ssh_keeper_core::{
    verify_os_user, AppSettings, ConfigStore, ConnectionTestResult, HostProfile, KeepaliveConfig,
    PasswordVault,
};

#[derive(Debug, Clone, Serialize)]
pub struct HostView {
    pub profile: HostProfile,
    pub has_password: bool,
    pub credential_key: String,
    pub effective_keepalive: KeepaliveConfig,
}

#[derive(Debug, Clone, Serialize)]
pub struct VscodeStatusView {
    pub settings_path: String,
    pub wrapper_path: Option<String>,
    pub wrapper_exists: bool,
    pub current_remote_ssh_path: Option<String>,
    pub is_bound: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct DashboardSnapshot {
    pub app_version: String,
    pub config_dir: String,
    pub settings: AppSettings,
    pub hosts: Vec<HostView>,
    pub vscode: VscodeStatusView,
}

#[derive(Debug, Clone, Deserialize)]
pub struct SaveHostRequest {
    pub alias: String,
    pub hostname: String,
    pub port: u16,
    pub user: String,
    pub password: Option<String>,
    pub clear_password: bool,
    pub identity_file: Option<String>,
    pub proxy_jump: Option<String>,
    pub remote_path: Option<String>,
    pub notes: Option<String>,
    pub keepalive: Option<KeepaliveConfig>,
    pub auto_sync: bool,
}

fn map_err<E: std::fmt::Display>(e: E) -> String {
    e.to_string()
}

fn resolve_wrapper_path() -> Option<PathBuf> {
    let bin_names: &[&str] = if cfg!(windows) {
        &["ssh-keeper-proxy.exe", "ssh-keeper-wrap.exe"]
    } else {
        &["ssh-keeper-proxy", "ssh-keeper-wrap"]
    };

    // 1. Check sibling directory of the desktop executable (Tauri externalBin places it here)
    if let Ok(exe) = env::current_exe() {
        if let Some(dir) = exe.parent() {
            for bin_name in bin_names {
                let sibling = dir.join(bin_name);
                if sibling.exists() {
                    return Some(sibling);
                }
            }
            // 2. Check workspace target/release or target/debug during development
            for ancestor in dir.ancestors().take(6) {
                for profile in ["release", "debug"] {
                    for bin_name in bin_names {
                        let candidate = ancestor.join("target").join(profile).join(bin_name);
                        if candidate.exists() {
                            return Some(candidate);
                        }
                    }
                }
            }
        }
    }

    // 3. Fallback: search PATH
    if let Some(path_var) = env::var_os("PATH") {
        for dir in env::split_paths(&path_var) {
            for bin_name in bin_names {
                let candidate = dir.join(bin_name);
                if candidate.is_file() {
                    return Some(candidate);
                }
            }
        }
    }

    None
}

fn ensure_space_free_wrapper(src: &PathBuf, store: &ConfigStore) -> PathBuf {
    if !src.to_string_lossy().contains(' ') {
        return src.clone();
    }
    let bin_name = if cfg!(windows) {
        "ssh-keeper-proxy.exe"
    } else {
        "ssh-keeper-proxy"
    };
    let target_dir = if !store.config_dir().to_string_lossy().contains(' ') {
        store.config_dir().to_path_buf()
    } else {
        env::temp_dir().join("ssh-keeper")
    };
    if fs::create_dir_all(&target_dir).is_ok() {
        let dest = target_dir.join(bin_name);
        let need_copy = match (fs::metadata(src), fs::metadata(&dest)) {
            (Ok(s), Ok(d)) => {
                s.len() != d.len()
                    || s.modified().ok() > d.modified().ok()
            }
            (Ok(_), Err(_)) => true,
            _ => false,
        };
        if !need_copy || fs::copy(src, &dest).is_ok() {
            return dest;
        }
    }
    src.clone()
}

fn build_vscode_status() -> VscodeStatusView {
    let settings_path = default_vscode_settings_path()
        .map(|p| p.to_string_lossy().to_string())
        .unwrap_or_default();
    let current = default_vscode_settings_path()
        .ok()
        .and_then(|p| get_vscode_ssh_path(&p).ok().flatten());
    let wrapper = resolve_wrapper_path();
    let wrapper_exists = wrapper.as_ref().is_some_and(|p| p.exists());
    let wrapper_str = wrapper.map(|p| p.to_string_lossy().to_string());
    let is_bound = match (&current, &wrapper_str) {
        (Some(cur), Some(w)) => {
            cur == w || cur.contains("ssh-keeper-proxy") || cur.contains("ssh-keeper-wrap")
        }
        (Some(cur), None) => cur.contains("ssh-keeper-proxy") || cur.contains("ssh-keeper-wrap"),
        _ => false,
    };

    VscodeStatusView {
        settings_path,
        wrapper_path: wrapper_str,
        wrapper_exists,
        current_remote_ssh_path: current,
        is_bound,
    }
}

#[tauri::command]
pub fn get_dashboard() -> Result<DashboardSnapshot, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let mut state = store.load().map_err(map_err)?;

    // Keep the space-free mirrored ssh-keeper-proxy up to date after an in-place upgrade.
    if let Some(raw_wrapper) = resolve_wrapper_path() {
        let _ = ensure_space_free_wrapper(&raw_wrapper, &store);
    }

    // On first launch only, automatically read existing entries from ~/.ssh/config
    // so the user sees their hosts immediately without resurrecting deleted hosts later.
    if !state.settings.initial_ssh_config_imported {
        if state.hosts.is_empty() {
            if let Ok(cfg_path) = default_ssh_config_path() {
                if cfg_path.exists() {
                    if let Ok(content) = fs::read_to_string(&cfg_path) {
                        let parsed = parse_ssh_config_hosts(&content);
                        for h in parsed {
                            let _ = store.upsert_host(h);
                        }
                    }
                }
            }
        }
        let _ = store.update_settings(|s| {
            s.initial_ssh_config_imported = true;
        });
        if let Ok(reloaded) = store.load() {
            state = reloaded;
        }
    }

    let vault = PasswordVault::new(store.clone(), state.settings.vault_backend);

    let hosts = state
        .hosts
        .into_iter()
        .map(|profile| {
            let key = profile.credential_key();
            let has_password = vault.has_password(&key);
            let effective_keepalive = profile
                .effective_keepalive(&state.settings.default_keepalive)
                .clone();
            HostView {
                profile,
                has_password,
                credential_key: key,
                effective_keepalive,
            }
        })
        .collect();

    Ok(DashboardSnapshot {
        app_version: env!("CARGO_PKG_VERSION").to_string(),
        config_dir: store.config_dir().to_string_lossy().to_string(),
        settings: state.settings,
        hosts,
        vscode: build_vscode_status(),
    })
}

#[tauri::command]
pub fn save_host(req: SaveHostRequest) -> Result<DashboardSnapshot, String> {
    if req.alias.trim().is_empty() || req.hostname.trim().is_empty() || req.user.trim().is_empty() {
        return Err("Alias, hostname, and username are required".into());
    }

    let store = ConfigStore::default_store().map_err(map_err)?;
    let state = store.load().map_err(map_err)?;
    let vault = PasswordVault::new(store.clone(), state.settings.vault_backend);

    let profile = HostProfile {
        alias: req.alias.trim().to_string(),
        hostname: req.hostname.trim().to_string(),
        port: if req.port == 0 { 22 } else { req.port },
        user: req.user.trim().to_string(),
        identity_file: req.identity_file.filter(|s| !s.trim().is_empty()),
        proxy_jump: req.proxy_jump.filter(|s| !s.trim().is_empty()),
        remote_path: req.remote_path.filter(|s| !s.trim().is_empty()),
        notes: req.notes.filter(|s| !s.trim().is_empty()),
        keepalive: req.keepalive,
        created_at: Utc::now(),
        updated_at: Utc::now(),
    };

    let cred_key = profile.credential_key();
    store.upsert_host(profile).map_err(map_err)?;

    if req.clear_password {
        vault.delete_password(&cred_key).map_err(map_err)?;
    } else if let Some(pw) = req.password {
        if !pw.is_empty() {
            vault.set_password(&cred_key, &pw).map_err(map_err)?;
        }
    }

    if req.auto_sync {
        if let Ok(cfg_path) = default_ssh_config_path() {
            let latest = store.load().map_err(map_err)?;
            sync_ssh_config(&cfg_path, &latest.hosts, &latest.settings.default_keepalive)
                .map_err(map_err)?;
        }
    }

    get_dashboard()
}

#[tauri::command]
pub fn delete_host(alias: String) -> Result<DashboardSnapshot, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let state = store.load().map_err(map_err)?;
    let vault = PasswordVault::new(store.clone(), state.settings.vault_backend);

    if let Some(removed) = store.remove_host(&alias).map_err(map_err)? {
        let _ = vault.delete_password(&removed.credential_key());
        if let Ok(cfg_path) = default_ssh_config_path() {
            let latest = store.load().map_err(map_err)?;
            sync_ssh_config(&cfg_path, &latest.hosts, &latest.settings.default_keepalive)
                .map_err(map_err)?;
        }
    }

    get_dashboard()
}

#[tauri::command]
pub fn update_settings(settings: AppSettings) -> Result<DashboardSnapshot, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    store
        .update_settings(|s| {
            let prev_vsc = s.previous_vscode_ssh_path.clone();
            let imported = s.initial_ssh_config_imported;
            *s = settings;
            if s.previous_vscode_ssh_path.is_none() {
                s.previous_vscode_ssh_path = prev_vsc;
            }
            s.initial_ssh_config_imported = imported || s.initial_ssh_config_imported;
        })
        .map_err(map_err)?;

    if let Ok(cfg_path) = default_ssh_config_path() {
        let latest = store.load().map_err(map_err)?;
        sync_ssh_config(&cfg_path, &latest.hosts, &latest.settings.default_keepalive)
            .map_err(map_err)?;
    }

    get_dashboard()
}

#[tauri::command]
pub fn sync_config() -> Result<String, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let state = store.load().map_err(map_err)?;
    let cfg_path = default_ssh_config_path().map_err(map_err)?;
    sync_ssh_config(&cfg_path, &state.hosts, &state.settings.default_keepalive).map_err(map_err)?;
    Ok(format!(
        "Synced {} host(s) to {}",
        state.hosts.len(),
        cfg_path.display()
    ))
}

#[tauri::command]
pub fn import_ssh_config() -> Result<usize, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let cfg_path = default_ssh_config_path().map_err(map_err)?;
    if !cfg_path.exists() {
        return Err(format!("SSH config file not found: {}", cfg_path.display()));
    }
    let content = fs::read_to_string(&cfg_path).map_err(map_err)?;
    let hosts = parse_ssh_config_hosts(&content);
    let mut imported = 0usize;
    for h in hosts {
        if store
            .find_host_by_alias(&h.alias)
            .map_err(map_err)?
            .is_none()
        {
            store.upsert_host(h).map_err(map_err)?;
            imported += 1;
        }
    }
    Ok(imported)
}

#[tauri::command]
pub fn toggle_vscode_binding(enable: bool) -> Result<VscodeStatusView, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let settings_path = default_vscode_settings_path().map_err(map_err)?;

    if enable {
        let raw_wrapper = resolve_wrapper_path().ok_or_else(|| {
            "Bundled ssh-keeper-proxy executable not found. Please reinstall the desktop app."
                .to_string()
        })?;
        // Mirror to a space-free path if the install directory contains spaces (common on Windows).
        let wrapper = ensure_space_free_wrapper(&raw_wrapper, &store);
        let prev = bind_vscode_ssh(&settings_path, &wrapper).map_err(map_err)?;
        if prev.as_deref() != wrapper.to_str() {
            store
                .update_settings(|s| {
                    s.previous_vscode_ssh_path = prev;
                })
                .map_err(map_err)?;
        }
    } else {
        let state = store.load().map_err(map_err)?;
        unbind_vscode_ssh(
            &settings_path,
            state.settings.previous_vscode_ssh_path.as_deref(),
        )
        .map_err(map_err)?;
    }

    Ok(build_vscode_status())
}

#[tauri::command]
pub fn open_in_vscode(alias: String) -> Result<(), String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let host = store
        .find_host_by_alias(&alias)
        .map_err(map_err)?
        .ok_or_else(|| format!("Host not found: {alias}"))?;
    launch_in_vscode(&host).map_err(map_err)
}

#[tauri::command]
pub fn open_in_terminal(alias: String) -> Result<(), String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let host = store
        .find_host_by_alias(&alias)
        .map_err(map_err)?
        .ok_or_else(|| format!("Host not found: {alias}"))?;
    let wrapper = resolve_wrapper_path().map(|p| p.to_string_lossy().to_string());
    launch_in_terminal(&host, wrapper.as_deref()).map_err(map_err)
}

#[tauri::command]
pub fn test_host_connection(alias: String) -> Result<ConnectionTestResult, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let host = store
        .find_host_by_alias(&alias)
        .map_err(map_err)?
        .ok_or_else(|| format!("Host not found: {alias}"))?;
    Ok(test_tcp_connection(&host.hostname, host.port, 5))
}

#[tauri::command]
pub fn reveal_host_password(alias: String) -> Result<String, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let state = store.load().map_err(map_err)?;
    let host = state
        .hosts
        .into_iter()
        .find(|h| h.alias == alias)
        .ok_or_else(|| format!("Host not found: {alias}"))?;

    let vault = PasswordVault::new(store, state.settings.vault_backend);
    let key = host.credential_key();
    if !vault.has_password(&key) {
        return Err(format!("No password saved for host {alias}"));
    }

    let reason = format!(
        "Verify your system account to view the password for \"{}\" ({})",
        host.alias, key
    );
    verify_os_user(&reason).map_err(map_err)?;

    vault
        .get_password(&key)
        .map_err(map_err)?
        .ok_or_else(|| format!("Password entry not found for host {alias}"))
}

#[derive(Debug, Clone, Serialize)]
pub struct UpdateInfoView {
    pub latest_version: String,
    pub release_url: String,
    pub download_url: String,
    pub notes: String,
    pub has_update: bool,
}

#[derive(Debug, Deserialize)]
struct LatestManifest {
    version: String,
    release_url: String,
    #[serde(default)]
    notes: String,
    #[serde(default)]
    downloads: LatestDownloads,
}

#[derive(Debug, Default, Deserialize)]
struct LatestDownloads {
    windows: Option<String>,
    macos: Option<String>,
    linux: Option<String>,
}

const LATEST_MANIFEST_URL: &str =
    "https://github.com/knowaywood/ssh-keeper/releases/latest/download/latest.json";

#[tauri::command]
pub async fn check_for_updates() -> Result<UpdateInfoView, String> {
    tauri::async_runtime::spawn_blocking(check_for_updates_blocking)
        .await
        .map_err(|e| format!("Update check task failed: {e}"))?
}

fn check_for_updates_blocking() -> Result<UpdateInfoView, String> {
    let current_version = env!("CARGO_PKG_VERSION");
    let client = reqwest::blocking::Client::builder()
        .timeout(std::time::Duration::from_secs(15))
        .user_agent(format!("ssh-keeper/{current_version}"))
        .build()
        .map_err(|e| format!("Failed to initialize HTTP client: {e}"))?;

    let resp = client
        .get(LATEST_MANIFEST_URL)
        .send()
        .map_err(|e| format!("Network error while checking updates: {e}"))?;

    if !resp.status().is_success() {
        return Err(format!(
            "Update check failed (HTTP {})",
            resp.status().as_u16()
        ));
    }

    let manifest: LatestManifest = resp
        .json()
        .map_err(|e| format!("Invalid update manifest format: {e}"))?;

    let latest_version = manifest.version.trim().trim_start_matches('v').to_string();
    let has_update = compare_semver(&latest_version, current_version) > 0;

    let os_download = {
        #[cfg(target_os = "windows")]
        {
            manifest.downloads.windows
        }
        #[cfg(target_os = "macos")]
        {
            manifest.downloads.macos
        }
        #[cfg(all(unix, not(target_os = "macos")))]
        {
            manifest.downloads.linux
        }
    };

    let download_url = os_download.unwrap_or_else(|| manifest.release_url.clone());

    Ok(UpdateInfoView {
        latest_version,
        release_url: manifest.release_url,
        download_url,
        notes: manifest.notes,
        has_update,
    })
}

fn compare_semver(a: &str, b: &str) -> i32 {
    let parse = |s: &str| -> Vec<u32> {
        s.split('.')
            .map(|p| p.parse::<u32>().unwrap_or(0))
            .collect()
    };
    let pa = parse(a);
    let pb = parse(b);
    let len = pa.len().max(pb.len());
    for i in 0..len {
        let da = pa.get(i).copied().unwrap_or(0);
        let db = pb.get(i).copied().unwrap_or(0);
        if da > db {
            return 1;
        }
        if da < db {
            return -1;
        }
    }
    0
}

#[tauri::command]
pub fn open_external_url(url: String) -> Result<(), String> {
    if !(url.starts_with("https://") || url.starts_with("http://")) {
        return Err("Only http/https URLs are supported".into());
    }
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("cmd")
            .args(["/C", "start", "", &url])
            .spawn()
            .map_err(map_err)?;
        return Ok(());
    }
    #[cfg(target_os = "macos")]
    {
        std::process::Command::new("open")
            .arg(&url)
            .spawn()
            .map_err(map_err)?;
        return Ok(());
    }
    #[cfg(all(unix, not(target_os = "macos")))]
    {
        std::process::Command::new("xdg-open")
            .arg(&url)
            .spawn()
            .map_err(map_err)?;
        Ok(())
    }
}
