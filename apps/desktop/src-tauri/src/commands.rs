#[cfg(not(windows))]
use std::env;
use std::fs;
use std::path::PathBuf;

use chrono::Utc;
use serde::{Deserialize, Serialize};
use ssh_keeper_core::launcher::{launch_in_terminal, launch_in_vscode, test_tcp_connection};
use ssh_keeper_core::ssh_config::default_ssh_config_path;
use ssh_keeper_core::vscode::{
    bind_vscode_ssh, default_vscode_settings_path, get_vscode_ssh_path, unbind_vscode_ssh,
};
use ssh_keeper_core::{
    verify_os_user, AppSettings, ConfigStore, ConnectionTestResult, CredentialStatus, HostProfile,
    HostView, KeepaliveConfig, PasswordVault,
};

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
    #[cfg(windows)]
    pub update_verified: bool,
    #[cfg(windows)]
    pub installation_warning: Option<String>,
    pub config_dir: String,
    pub settings: AppSettings,
    pub hosts: Vec<HostView>,
    pub vscode: VscodeStatusView,
}

#[derive(Debug, Clone, Deserialize)]
pub struct SaveHostRequest {
    pub original_alias: Option<String>,
    pub alias: String,
    pub hostname: String,
    pub port: u16,
    pub user: String,
    pub password: Option<String>,
    pub clear_password: bool,
    pub identity_file: Option<String>,
    pub certificate_file: Option<String>,
    pub proxy_jump: Option<String>,
    pub remote_path: Option<String>,
    pub notes: Option<String>,
    pub keepalive: Option<KeepaliveConfig>,
    pub auto_sync: bool,
}

fn map_err<E: std::fmt::Display>(e: E) -> String {
    e.to_string()
}

#[cfg(windows)]
fn resolve_wrapper_path() -> Option<PathBuf> {
    crate::windows_proxy::path().ok()
}

#[cfg(not(windows))]
fn resolve_wrapper_path() -> Option<PathBuf> {
    let bin_names = &["ssh-keeper-proxy", "ssh-keeper-wrap"];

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

#[cfg(not(windows))]
fn ensure_space_free_wrapper(src: &PathBuf, store: &ConfigStore) -> PathBuf {
    if !src.to_string_lossy().contains(' ') {
        return src.clone();
    }
    let bin_name = "ssh-keeper-proxy";
    let target_dir = if !store.config_dir().to_string_lossy().contains(' ') {
        store.config_dir().to_path_buf()
    } else {
        env::temp_dir().join("ssh-keeper")
    };
    if fs::create_dir_all(&target_dir).is_ok() {
        let dest = target_dir.join(bin_name);
        let need_copy = match (fs::metadata(src), fs::metadata(&dest)) {
            (Ok(s), Ok(d)) => s.len() != d.len() || s.modified().ok() > d.modified().ok(),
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
    #[cfg(windows)]
    let is_bound = current
        .as_ref()
        .zip(wrapper_str.as_ref())
        .is_some_and(|(a, b)| {
            a.replace('/', "\\")
                .eq_ignore_ascii_case(&b.replace('/', "\\"))
        });
    #[cfg(not(windows))]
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
    #[cfg(not(windows))]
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
                        store.import_new_hosts(&content).map_err(map_err)?;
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

    let mut has_password = vault.presence_lookup();
    let hosts = state
        .hosts
        .into_iter()
        .map(|profile| {
            let key = profile.credential_key();
            let status = match has_password(&key) {
                Err(_) => CredentialStatus::VaultError,
                Ok(false) => CredentialStatus::Missing,
                Ok(true) => ssh_keeper_core::auth::AuthGate::saved_status(
                    &store,
                    &key,
                    state.settings.vault_backend,
                )
                .unwrap_or(CredentialStatus::StatusError),
            };
            HostView::new(profile, status, &state.settings.default_keepalive)
        })
        .collect();

    #[cfg(windows)]
    let verification = crate::windows_proxy::verify_installation(&store);
    Ok(DashboardSnapshot {
        #[cfg(windows)]
        update_verified: matches!(verification, Ok(true)),
        #[cfg(windows)]
        installation_warning: verification.err(),
        app_version: env!("CARGO_PKG_VERSION").to_string(),
        config_dir: store.config_dir().to_string_lossy().to_string(),
        settings: state.settings,
        hosts,
        vscode: build_vscode_status(),
    })
}

#[derive(Serialize)]
pub struct SavedHost {
    #[serde(flatten)]
    dashboard: DashboardSnapshot,
    warning: Option<String>,
}

#[tauri::command]
pub fn save_host(req: SaveHostRequest) -> Result<SavedHost, String> {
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
        certificate_file: req.certificate_file.filter(|s| !s.trim().is_empty()),
        proxy_jump: req.proxy_jump.filter(|s| !s.trim().is_empty()),
        remote_path: req.remote_path.filter(|s| !s.trim().is_empty()),
        notes: req.notes.filter(|s| !s.trim().is_empty()),
        keepalive: req.keepalive,
        created_at: Utc::now(),
        updated_at: Utc::now(),
    };

    let cred_key = profile.credential_key();
    store
        .save_host_edit(req.original_alias.as_deref(), profile)
        .map_err(map_err)?;

    // The alias is already committed. Return the refreshed list even when a
    // subsequent operation fails, so a retry never edits a stale alias.
    let mut warnings = Vec::new();
    let credential = if req.clear_password {
        vault.delete_password(&cred_key)
    } else if let Some(pw) = req.password.filter(|pw| !pw.is_empty()) {
        vault.set_password(&cred_key, &pw).map(|_| ())
    } else {
        Ok(())
    };
    if let Err(err) = credential {
        warnings.push(format!("Credential update failed: {err}"));
    }
    if req.auto_sync {
        if let Err(err) = sync_store(&store) {
            warnings.push(format!(
                "SSH config sync failed: {err}. Retry with Sync Config."
            ));
        }
    }
    Ok(SavedHost {
        dashboard: get_dashboard()?,
        warning: (!warnings.is_empty()).then(|| warnings.join(" ")),
    })
}

#[tauri::command]
pub fn delete_host(alias: String) -> Result<DashboardSnapshot, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    if store.remove_host(&alias).map_err(map_err)?.is_some() {
        sync_store(&store)?;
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

    sync_store(&store)?;

    get_dashboard()
}

#[tauri::command]
pub fn sync_config() -> Result<String, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    sync_store(&store)
}

fn sync_store(store: &ConfigStore) -> Result<String, String> {
    let path = default_ssh_config_path().map_err(map_err)?;
    let count = store.sync_hosts(&path).map_err(|e| format!("{e:#}"))?;
    Ok(format!("Synced {count} host(s) to {}", path.display()))
}

#[derive(Serialize)]
pub struct TransferResult {
    #[serde(skip_serializing_if = "Option::is_none")]
    recovery_code: Option<String>,
    message: String,
    sync_error: Option<String>,
}

// A completed transfer must never be repeated just to retry the SSH config write.
fn finish_transfer(store: &ConfigStore, message: String) -> TransferResult {
    match sync_store(store) {
        Ok(summary) => TransferResult {
            recovery_code: None,
            message: format!("{message} {summary}"),
            sync_error: None,
        },
        Err(error) => TransferResult {
            recovery_code: None,
            message,
            sync_error: Some(error),
        },
    }
}

#[tauri::command]
pub fn import_ssh_config() -> Result<usize, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let cfg_path = default_ssh_config_path().map_err(map_err)?;
    if !cfg_path.exists() {
        return Err(format!("SSH config file not found: {}", cfg_path.display()));
    }
    let content = fs::read_to_string(&cfg_path).map_err(map_err)?;
    store.import_new_hosts(&content).map_err(map_err)
}

#[tauri::command]
pub fn toggle_vscode_binding(enable: bool) -> Result<VscodeStatusView, String> {
    let store = ConfigStore::default_store().map_err(map_err)?;
    let settings_path = default_vscode_settings_path().map_err(map_err)?;

    if enable {
        #[cfg(windows)]
        let wrapper = crate::windows_proxy::path()?;
        #[cfg(not(windows))]
        let raw_wrapper = resolve_wrapper_path().ok_or_else(|| {
            "Bundled ssh-keeper-proxy executable not found. Please reinstall the desktop app."
                .to_string()
        })?;
        #[cfg(not(windows))]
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

fn host_for_launch(alias: &str) -> Result<HostProfile, String> {
    let path = default_ssh_config_path().map_err(map_err)?;
    ConfigStore::default_store()
        .map_err(map_err)?
        .host_for_launch(alias, &path)
        .map_err(|e| format!("{e:#}"))
}

#[tauri::command]
pub fn open_in_vscode(alias: String) -> Result<(), String> {
    let host = host_for_launch(&alias)?;
    launch_in_vscode(&host).map_err(map_err)
}

#[tauri::command]
pub fn open_in_terminal(alias: String) -> Result<(), String> {
    let host = host_for_launch(&alias)?;
    #[cfg(windows)]
    let wrapper = Some(crate::windows_proxy::path()?.to_string_lossy().into_owned());
    #[cfg(not(windows))]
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
    pub notes: String,
    pub has_update: bool,
}

#[derive(Debug, Deserialize, Serialize)]
struct LatestManifest {
    version: String,
    #[serde(default)]
    notes: String,
}

const RELEASES: &str = "https://github.com/knowaywood/ssh-keeper/releases";

fn update_info(manifest: LatestManifest) -> Result<UpdateInfoView, String> {
    let current = env!("CARGO_PKG_VERSION");
    let latest =
        semver::Version::parse(manifest.version.trim().trim_start_matches('v')).map_err(map_err)?;
    let info = UpdateInfoView {
        latest_version: latest.to_string(),
        release_url: format!("{RELEASES}/tag/v{latest}"),
        notes: manifest.notes,
        has_update: latest > semver::Version::parse(current).map_err(map_err)?,
    };
    Ok(info)
}

// Only cache public release metadata. Installation still fetches and verifies
// the signed update independently of the display cache.
fn recent_update(path: &std::path::Path) -> Option<UpdateInfoView> {
    let file = fs::File::open(path).ok()?;
    let metadata = file.metadata().ok()?;
    if !metadata.is_file()
        || metadata.len() > 256 * 1024
        || metadata.modified().ok()?.elapsed().ok()?.as_secs() >= 3600
    {
        return None;
    }
    update_info(serde_json::from_reader(file).ok()?).ok()
}

fn cache_update(path: &std::path::Path, manifest: &LatestManifest) -> std::io::Result<()> {
    let mut tmp =
        tempfile::NamedTempFile::new_in(path.parent().unwrap_or(std::path::Path::new(".")))?;
    serde_json::to_writer(&mut tmp, manifest)?;
    tmp.persist(path)?;
    Ok(())
}

#[tauri::command]
pub async fn check_for_updates(silent: Option<bool>) -> Result<UpdateInfoView, String> {
    let current = env!("CARGO_PKG_VERSION");
    let cache = ConfigStore::default_store()
        .ok()
        .map(|s| s.config_dir().join("update-cache.json"));
    if silent.unwrap_or(false) {
        if let Some(info) = cache.as_deref().and_then(recent_update) {
            return Ok(info);
        }
    }
    let manifest: LatestManifest = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(15))
        .https_only(true)
        .user_agent(format!("ssh-keeper/{current}"))
        .build()
        .map_err(map_err)?
        .get(format!("{RELEASES}/latest/download/latest.json"))
        .send()
        .await
        .and_then(|response| response.error_for_status())
        .map_err(map_err)?
        .json()
        .await
        .map_err(map_err)?;
    let info = update_info(manifest)?;
    if let Some(path) = cache {
        let _ = cache_update(
            &path,
            &LatestManifest {
                version: info.latest_version.clone(),
                notes: info.notes.clone(),
            },
        );
    }
    Ok(info)
}

#[tauri::command]
pub async fn install_update(app: tauri::AppHandle, version: String) -> Result<(), String> {
    use std::time::Duration;
    use tauri_plugin_updater::UpdaterExt;

    use tauri::Manager;
    let installing = app.state::<crate::tray::Installing>();
    let _guard = installing.begin()?;

    // Recheck the configured endpoint. The webview only supplies the version
    // the user confirmed, never an installer URL or verification key.
    let mut update = app
        .updater_builder()
        .timeout(Duration::from_secs(15))
        .build()
        .map_err(map_err)?
        .check()
        .await
        .map_err(map_err)?
        .ok_or("No newer release is available")?;
    if update.version != version {
        return Err("The release changed. Check for updates again.".into());
    }
    if !update
        .download_url
        .as_str()
        .starts_with(&format!("{RELEASES}/download/v{version}/"))
    {
        return Err("Unexpected update download location".into());
    }
    update.timeout = Some(Duration::from_secs(300));
    #[cfg(windows)]
    {
        let bytes = update.download(|_, _| {}, || {}).await.map_err(map_err)?;
        let store = ConfigStore::default_store().map_err(map_err)?;
        crate::update_status::record(store.config_dir(), &version)?;
        return update.install(bytes).map_err(map_err);
    }
    #[cfg(not(windows))]
    {
        update
            .download_and_install(|_, _| {}, || {})
            .await
            .map_err(map_err)?;
        app.restart()
    }
}

#[tauri::command]
pub fn open_external_url(url: String) -> Result<(), String> {
    let version = url
        .strip_prefix(&format!("{RELEASES}/tag/v"))
        .ok_or("Invalid release page")?;
    semver::Version::parse(version).map_err(map_err)?;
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

#[tauri::command]
pub async fn export_backup(
    app: tauri::AppHandle,
    options: ssh_keeper_core::backup::ExportOptions,
) -> Result<TransferResult, String> {
    use std::io::Write;
    use tauri::Manager;
    let dir = app.path().download_dir().map_err(map_err)?;
    tauri::async_runtime::spawn_blocking(move || {
        let store = ConfigStore::default_store().map_err(map_err)?;
        let archive = ssh_keeper_core::backup::export_migration(&store, &options)
            .map_err(|err| format!("{err:#}"))?;
        fs::create_dir_all(&dir).map_err(map_err)?;
        let path = dir.join(format!(
            "ssh-keeper-{}.sshk",
            Utc::now().format("%Y%m%d-%H%M%S")
        ));
        let mut file = tempfile::NamedTempFile::new_in(dir).map_err(map_err)?;
        file.write_all(&archive.data).map_err(map_err)?;
        file.as_file().sync_all().map_err(map_err)?;
        file.persist_noclobber(&path).map_err(map_err)?;
        let mut message = format!(
            "Encrypted backup with {} SSH keys saved to {}.",
            archive.key_count, path.display()
        );
        if archive.remember(&store).is_err() {
            message.push_str(" Local unlock unavailable. Save the recovery code now or this backup will be inaccessible.");
        }
        let mut result = finish_transfer(&store, message);
        result.recovery_code = Some(archive.recovery_code.to_string());
        Ok(result)
    })
    .await
    .map_err(map_err)?
}

#[tauri::command]
pub async fn unlock_backup(data: String) -> Result<Option<String>, String> {
    tauri::async_runtime::spawn_blocking(move || {
        let store = ConfigStore::default_store().map_err(map_err)?;
        ssh_keeper_core::backup::local_recovery_code(&store, &data).map_err(map_err)
    })
    .await
    .map_err(map_err)?
}

#[tauri::command]
pub async fn preview_backup(
    data: String,
    passphrase: String,
) -> Result<ssh_keeper_core::backup::Preview, String> {
    tauri::async_runtime::spawn_blocking(move || {
        let store = ConfigStore::default_store().map_err(map_err)?;
        ssh_keeper_core::backup::preview(&store, &data, &passphrase).map_err(map_err)
    })
    .await
    .map_err(map_err)?
}

#[tauri::command]
pub async fn import_backup(
    data: String,
    passphrase: String,
    options: ssh_keeper_core::backup::ImportOptions,
    reviewed: ssh_keeper_core::backup::Preview,
) -> Result<TransferResult, String> {
    tauri::async_runtime::spawn_blocking(move || {
        let store = ConfigStore::default_store().map_err(map_err)?;
        let message = ssh_keeper_core::backup::import_selected(
            &store,
            &data,
            &passphrase,
            &options,
            &reviewed,
        )
        .map_err(map_err)?;
        Ok(finish_transfer(&store, message))
    })
    .await
    .map_err(map_err)?
}

#[cfg(test)]
mod update_cache_tests {
    use super::*;

    #[test]
    fn only_valid_recent_manifests_survive_relaunch() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("update-cache.json");
        assert!(recent_update(&path).is_none());
        fs::write(&path, b"broken").unwrap();
        assert!(recent_update(&path).is_none());
        cache_update(
            &path,
            &LatestManifest {
                version: "v999.0.0".into(),
                notes: "new".into(),
            },
        )
        .unwrap();
        let info = recent_update(&path).unwrap();
        assert!(info.has_update);
        assert_eq!(info.notes, "new");
        fs::File::options()
            .write(true)
            .open(&path)
            .unwrap()
            .set_modified(std::time::SystemTime::now() - std::time::Duration::from_secs(3601))
            .unwrap();
        assert!(recent_update(&path).is_none());
    }
}
