mod prompt;

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode, Stdio};

use anyhow::{anyhow, Context, Result};
use chrono::Utc;
use ssh_keeper_core::ssh_args::{inject_keepalive_args, parse_ssh_args};
use ssh_keeper_core::{ConfigStore, HostProfile, PasswordVault};

const ENV_ASKPASS_MODE: &str = "SSH_KEEPER_ASKPASS_MODE";
const ENV_ORIG_ASKPASS: &str = "SSH_KEEPER_ORIG_ASKPASS";
const ENV_CRED_KEY: &str = "SSH_KEEPER_CRED_KEY";
const ENV_ALIAS: &str = "SSH_KEEPER_ALIAS";
const ENV_STATE_FILE: &str = "SSH_KEEPER_STATE_FILE";

fn main() -> ExitCode {
    match run() {
        Ok(code) => ExitCode::from(code as u8),
        Err(err) => {
            eprintln!("[ssh-keeper-wrap] error: {err:#}");
            ExitCode::from(1)
        }
    }
}

fn run() -> Result<i32> {
    if env::var(ENV_ASKPASS_MODE).ok().as_deref() == Some("1") {
        return run_askpass_mode();
    }
    run_wrapper_mode()
}

fn run_wrapper_mode() -> Result<i32> {
    let args: Vec<String> = env::args().skip(1).collect();
    let store = ConfigStore::default_store()?;
    let state = store.load().unwrap_or_default();

    let real_ssh = find_real_ssh(state.settings.system_ssh_path.as_deref())?;
    let parsed = parse_ssh_args(&args);

    // Forward informational commands (-V, -G, -Q, -O) untouched.
    if parsed.passthrough_only {
        let status = Command::new(&real_ssh)
            .args(&args)
            .stdin(Stdio::inherit())
            .stdout(Stdio::inherit())
            .stderr(Stdio::inherit())
            .status()
            .with_context(|| format!("failed to execute {}", real_ssh.display()))?;
        return Ok(status.code().unwrap_or(1));
    }

    // Match host profile if configured in ssh-keeper.
    let matched_host = parsed.host.as_deref().and_then(|h| {
        store
            .find_host_by_target(h, parsed.user.as_deref(), parsed.port)
            .ok()
            .flatten()
    });

    let keepalive = matched_host
        .as_ref()
        .map(|h| h.effective_keepalive(&state.settings.default_keepalive))
        .unwrap_or(&state.settings.default_keepalive);

    let final_args = inject_keepalive_args(&args, &parsed, keepalive);

    // Build canonical credential key for password lookup & recording.
    let cred_key = if let Some(ref host) = matched_host {
        host.credential_key()
    } else if let Some(ref host) = parsed.host {
        let user = parsed
            .user
            .clone()
            .or_else(|| env::var("USER").ok())
            .or_else(|| env::var("USERNAME").ok())
            .unwrap_or_else(|| "root".to_string());
        let port = parsed.port.unwrap_or(22);
        format!("{user}@{host}:{port}")
    } else {
        String::new()
    };

    let self_exe = env::current_exe().context("cannot determine ssh-keeper-wrap executable path")?;
    let askpass_exe = ensure_space_free_askpass_path(&self_exe, &store);
    let state_file = tempfile::Builder::new()
        .prefix("ssh-keeper-state-")
        .tempfile()?;
    let state_file_path = state_file.path().to_path_buf();
    fs::write(&state_file_path, "{}")?;

    // Preserve any upstream SSH_ASKPASS (such as VS Code Remote-SSH's native top-bar prompt)
    // so we can delegate to it when a password isn't stored yet and save the entered password.
    let orig_askpass = env::var("SSH_ASKPASS").ok().filter(|v| {
        let trimmed = v.trim();
        !trimmed.is_empty()
            && Path::new(trimmed) != self_exe.as_path()
            && Path::new(trimmed) != askpass_exe.as_path()
    });

    let mut cmd = Command::new(&real_ssh);
    cmd.args(&final_args)
        .stdin(Stdio::inherit())
        .stdout(Stdio::inherit())
        .stderr(Stdio::inherit())
        .env("SSH_ASKPASS", &askpass_exe)
        .env("SSH_ASKPASS_REQUIRE", "force")
        .env(ENV_ASKPASS_MODE, "1")
        .env(ENV_CRED_KEY, &cred_key)
        .env(ENV_STATE_FILE, &state_file_path);

    if let Some(ref orig) = orig_askpass {
        cmd.env(ENV_ORIG_ASKPASS, orig);
    }

    if let Some(ref host) = matched_host {
        cmd.env(ENV_ALIAS, &host.alias);
    }

    // Older OpenSSH (< 8.4) only invokes SSH_ASKPASS when DISPLAY is non-empty.
    if env::var("DISPLAY").map_or(true, |v| v.is_empty()) {
        cmd.env("DISPLAY", "ssh-keeper:0");
    }

    let status = cmd
        .status()
        .with_context(|| format!("failed to execute {}", real_ssh.display()))?;

    drop(state_file);
    Ok(status.code().unwrap_or(1))
}

fn run_askpass_mode() -> Result<i32> {
    let prompt_text = env::args().nth(1).unwrap_or_default();
    let lower = prompt_text.to_ascii_lowercase();

    let store = ConfigStore::default_store()?;
    let state = store.load().unwrap_or_default();

    // 1. Handle host key confirmation prompts.
    if lower.contains("continue connecting") || lower.contains("(yes/no") {
        if state.settings.auto_accept_host_key {
            println!("yes");
            return Ok(0);
        }
        if let Some(reply) = delegate_orig_askpass(&prompt_text) {
            println!("{reply}");
            return Ok(0);
        }
        let accepted = prompt::prompt_yes_no("SSH Keeper - Host Key Verification", &prompt_text)?;
        if accepted {
            println!("yes");
            return Ok(0);
        } else {
            println!("no");
            return Ok(1);
        }
    }

    // 2. Handle password / passphrase prompts.
    let fallback_cred_key = env::var(ENV_CRED_KEY).unwrap_or_default();
    let alias = env::var(ENV_ALIAS).ok();
    let state_file = env::var(ENV_STATE_FILE).ok();

    // Parse `user@host` directly from OpenSSH's prompt (e.g. "gilgamesh@10.125.55.153's password:")
    // so ProxyJump / bastion prompts resolve to their own credential key instead of clobbering the target.
    let (cred_key, parsed_prompt_host) =
        resolve_prompt_cred_key(&prompt_text, &fallback_cred_key, &store);

    let attempt = read_and_increment_attempt(state_file.as_deref(), &cred_key);

    let vault = PasswordVault::new(store.clone(), state.settings.vault_backend);

    // First attempt: try stored password from vault.
    if attempt == 0 {
        if !cred_key.is_empty() {
            if let Ok(Some(pw)) = vault.get_password(&cred_key) {
                println!("{pw}");
                return Ok(0);
            }
        }
        if cred_key == fallback_cred_key {
            if let Some(ref a) = alias {
                if let Ok(Some(pw)) = vault.get_password(a) {
                    println!("{pw}");
                    return Ok(0);
                }
            }
        }
    }

    // Either no password was stored yet, or the stored password failed (attempt >= 1).
    // First try delegating to upstream SSH_ASKPASS (e.g. VS Code's own top-bar password input)
    // so the user gets the familiar VS Code prompt AND we automatically save the password.
    if let Some(new_pw) = delegate_orig_askpass(&prompt_text) {
        if state.settings.auto_record_passwords && !cred_key.is_empty() && !new_pw.is_empty() {
            let _ = vault.set_password(&cred_key, &new_pw);
            ensure_host_recorded(&store, &cred_key, parsed_prompt_host.as_ref());
        }
        println!("{new_pw}");
        return Ok(0);
    }

    let display_target = if !cred_key.is_empty() {
        cred_key.as_str()
    } else {
        prompt_text.as_str()
    };

    let dialog_msg = if attempt == 0 {
        format!("Enter SSH password for {display_target} (will be saved encrypted):")
    } else {
        format!("Authentication failed for {display_target}. Please re-enter password:")
    };

    match prompt::prompt_password("SSH Keeper - Password", &dialog_msg)? {
        Some(new_pw) => {
            if state.settings.auto_record_passwords && !cred_key.is_empty() {
                let _ = vault.set_password(&cred_key, &new_pw);
                ensure_host_recorded(&store, &cred_key, parsed_prompt_host.as_ref());
            }
            println!("{new_pw}");
            Ok(0)
        }
        None => {
            // User cancelled dialog -> abort SSH auth cleanly.
            Ok(1)
        }
    }
}

/// Extract `(user, host)` from standard OpenSSH password prompts like:
/// `gilgamesh@10.125.55.153's password:` or `(alice@host) Password:`.
fn parse_user_host_from_prompt(prompt_text: &str) -> Option<(String, String)> {
    for raw_token in prompt_text.split_whitespace() {
        let token = raw_token.trim_matches(|c: char| {
            matches!(c, '(' | ')' | ':' | '\'' | '"' | ',' | ';')
        });
        let token = token.strip_suffix("'s").unwrap_or(token);
        if let Some((u, h)) = token.split_once('@') {
            let u = u.trim();
            let h = h.trim_end_matches("'s").trim();
            if !u.is_empty() && !h.is_empty() && !h.contains('@') {
                return Some((u.to_string(), h.to_string()));
            }
        }
    }
    None
}

fn resolve_prompt_cred_key(
    prompt_text: &str,
    fallback_cred_key: &str,
    store: &ConfigStore,
) -> (String, Option<(String, String)>) {
    if let Some((u, h)) = parse_user_host_from_prompt(prompt_text) {
        // If fallback already matches this user & host (e.g. with non-22 port), keep its exact port.
        if let Some((fu_fh, _port)) = fallback_cred_key.rsplit_once(':') {
            if fu_fh.eq_ignore_ascii_case(&format!("{u}@{h}")) {
                return (fallback_cred_key.to_string(), Some((u, h)));
            }
        }
        // Otherwise look up in ConfigStore (handles ProxyJump bastion hosts cleanly).
        if let Ok(Some(matched)) = store.find_host_by_target(&h, Some(&u), None) {
            return (matched.credential_key(), Some((u, h)));
        }
        return (format!("{u}@{h}:22"), Some((u, h)));
    }
    (fallback_cred_key.to_string(), None)
}

fn read_and_increment_attempt(state_file: Option<&str>, cred_key: &str) -> u32 {
    let Some(path) = state_file else {
        return 0;
    };
    let mut map: std::collections::BTreeMap<String, u32> = fs::read_to_string(path)
        .ok()
        .and_then(|raw| serde_json::from_str(&raw).ok())
        .unwrap_or_default();
    let count = map.get(cred_key).copied().unwrap_or(0);
    map.insert(cred_key.to_string(), count + 1);
    if let Ok(serialized) = serde_json::to_string(&map) {
        let _ = fs::write(path, serialized);
    }
    count
}

fn ensure_host_recorded(
    store: &ConfigStore,
    cred_key: &str,
    prompt_user_host: Option<&(String, String)>,
) {
    let (user, host, port) = if let Some((uh, p_str)) = cred_key.rsplit_once(':') {
        if let (Some((u, h)), Ok(p)) = (uh.split_once('@'), p_str.parse::<u16>()) {
            (u.to_string(), h.to_string(), p)
        } else {
            return;
        }
    } else if let Some((u, h)) = prompt_user_host {
        (u.clone(), h.clone(), 22)
    } else {
        return;
    };

    if store
        .find_host_by_target(&host, Some(&user), Some(port))
        .ok()
        .flatten()
        .is_some()
    {
        return;
    }

    let now = Utc::now();
    let profile = HostProfile {
        alias: host.clone(),
        hostname: host,
        port,
        user,
        identity_file: None,
        proxy_jump: None,
        remote_path: None,
        notes: Some("Auto-recorded from VS Code connection".to_string()),
        keepalive: None,
        created_at: now,
        updated_at: now,
    };
    let _ = store.upsert_host(profile);
}

/// Invoke the upstream `SSH_ASKPASS` helper (e.g. VS Code Remote-SSH's native password bar)
/// with clean environment variables so it displays its normal UI and returns the user's input.
fn delegate_orig_askpass(prompt_text: &str) -> Option<String> {
    let orig = env::var(ENV_ORIG_ASKPASS).ok()?;
    let orig = orig.trim();
    if orig.is_empty() {
        return None;
    }

    let mut cmd = build_askpass_command(orig, prompt_text);
    cmd.env_remove(ENV_ASKPASS_MODE)
        .env_remove(ENV_ORIG_ASKPASS)
        .env("SSH_ASKPASS", orig);

    let out = cmd.output().ok()?;
    if !out.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&out.stdout)
        .trim_end_matches(['\r', '\n'])
        .to_string();
    Some(text)
}

fn build_askpass_command(program: &str, prompt_text: &str) -> Command {
    #[cfg(windows)]
    {
        let lower = program.to_ascii_lowercase();
        if lower.ends_with(".bat") || lower.ends_with(".cmd") {
            let mut cmd = Command::new("cmd");
            cmd.args(["/C", program, prompt_text]);
            return cmd;
        }
    }
    let mut cmd = Command::new(program);
    cmd.arg(prompt_text);
    cmd
}

/// On Windows, OpenSSH can fail to invoke `SSH_ASKPASS` when the path contains spaces
/// (for example `C:\Program Files\SSH Keeper\ssh-keeper-proxy.exe`).
/// If the current executable path contains spaces, mirror it into a space-free path.
fn ensure_space_free_askpass_path(self_exe: &Path, store: &ConfigStore) -> PathBuf {
    let path_str = self_exe.to_string_lossy();
    if !path_str.contains(' ') {
        return self_exe.to_path_buf();
    }

    let bin_name = if cfg!(windows) {
        "ssh-keeper-proxy.exe"
    } else {
        "ssh-keeper-proxy"
    };

    // Try config_dir first if it has no spaces, otherwise fall back to system temp dir.
    let target_dir = if !store.config_dir().to_string_lossy().contains(' ') {
        store.config_dir().to_path_buf()
    } else {
        env::temp_dir().join("ssh-keeper")
    };

    if fs::create_dir_all(&target_dir).is_ok() {
        let dest = target_dir.join(bin_name);
        let need_copy = match (fs::metadata(self_exe), fs::metadata(&dest)) {
            (Ok(src_m), Ok(dst_m)) => src_m.len() != dst_m.len(),
            (Ok(_), Err(_)) => true,
            _ => false,
        };
        if !need_copy || fs::copy(self_exe, &dest).is_ok() {
            return dest;
        }
    }

    self_exe.to_path_buf()
}

/// Locate the real system `ssh` binary while avoiding recursive invocation of `ssh-keeper-wrap`.
fn find_real_ssh(configured: Option<&str>) -> Result<PathBuf> {
    if let Some(explicit) = configured {
        let p = PathBuf::from(explicit);
        if p.exists() {
            return Ok(p);
        }
    }

    let self_canon = env::current_exe().ok().and_then(|p| fs::canonicalize(p).ok());
    let ssh_name = if cfg!(windows) { "ssh.exe" } else { "ssh" };

    if let Some(path_var) = env::var_os("PATH") {
        for dir in env::split_paths(&path_var) {
            let candidate = dir.join(ssh_name);
            if candidate.is_file() {
                let cand_canon = fs::canonicalize(&candidate).ok();
                if self_canon.is_some() && cand_canon == self_canon {
                    continue;
                }
                return Ok(candidate);
            }
        }
    }

    // Common fallback locations
    #[cfg(windows)]
    {
        let fallback = Path::new(r"C:\Windows\System32\OpenSSH\ssh.exe");
        if fallback.is_file() {
            return Ok(fallback.to_path_buf());
        }
    }
    #[cfg(unix)]
    {
        for fallback in ["/usr/bin/ssh", "/usr/local/bin/ssh", "/bin/ssh"] {
            let p = Path::new(fallback);
            if p.is_file() {
                return Ok(p.to_path_buf());
            }
        }
    }

    Err(anyhow!(
        "could not locate system ssh executable; configure `system_ssh_path` in ssh-keeper"
    ))
}
