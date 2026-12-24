mod askpass;
mod diagnostics;
mod prompt;
mod record;

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode, Stdio};

use anyhow::{anyhow, Context, Result};
use ssh_keeper_core::ssh_args::{inject_keepalive_args, parse_ssh_args};
use ssh_keeper_core::ConfigStore;

const ENV_ASKPASS_MODE: &str = "SSH_KEEPER_ASKPASS_MODE";
const ENV_ORIG_ASKPASS: &str = "SSH_KEEPER_ORIG_ASKPASS";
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
    // The desktop checks a freshly extracted proxy before switching clients.
    if env::args_os()
        .skip(1)
        .eq([std::ffi::OsStr::new("--ssh-keeper-proxy-version")])
    {
        println!("{}", env!("CARGO_PKG_VERSION"));
        return Ok(0);
    }
    if env::var(ENV_ASKPASS_MODE).ok().as_deref() == Some("1") {
        return askpass::run();
    }
    run_wrapper_mode()
}

fn run_wrapper_mode() -> Result<i32> {
    let args: Vec<String> = env::args().skip(1).collect();
    let store = ConfigStore::default_store()?;
    let state = store.load()?;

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
    let matched_host = parsed
        .host
        .as_deref()
        .map(|h| store.find_host_by_target(h, parsed.user.as_deref(), parsed.port))
        .transpose()?
        .flatten();

    let keepalive = matched_host
        .as_ref()
        .map(|h| h.effective_keepalive(&state.settings.default_keepalive))
        .unwrap_or(&state.settings.default_keepalive);

    let final_args = inject_keepalive_args(&args, &parsed, keepalive);

    let jump = parsed
        .proxy_jump
        .as_deref()
        .or_else(|| matched_host.as_ref()?.proxy_jump.as_deref());
    let session = askpass::Session::new(&store, matched_host.as_ref(), jump)?;

    let self_exe =
        env::current_exe().context("cannot determine ssh-keeper-wrap executable path")?;
    let askpass_exe = ensure_space_free_askpass_path(&self_exe, &store);
    let state_file = tempfile::Builder::new()
        .prefix("ssh-keeper-state-")
        .tempfile()?;
    let state_file_path = state_file.path().to_path_buf();
    fs::write(&state_file_path, serde_json::to_vec(&session)?)?;

    // Preserve any upstream SSH_ASKPASS (such as VS Code Remote-SSH's native top-bar prompt)
    // to preserve its native UI for manual authentication.
    let orig_askpass = env::var("SSH_ASKPASS").ok().filter(|v| {
        let trimmed = v.trim();
        !trimmed.is_empty()
            && Path::new(trimmed) != self_exe.as_path()
            && Path::new(trimmed) != askpass_exe.as_path()
    });

    let mut cmd = Command::new(&real_ssh);
    cmd.env_remove(record::KEY_ENV);
    let proxied = jump.is_some_and(|j| !j.eq_ignore_ascii_case("none"));
    let record_passwords = state.settings.auto_record_passwords && !proxied;
    let observe_login = (record_passwords || matched_host.is_some())
        && parsed.host.is_some()
        && !args.iter().any(|a| {
            a.starts_with("-q")
                || a.starts_with("-E")
                || a.to_ascii_lowercase().contains("loglevel")
        });
    let recorder = observe_login.then(|| {
        cmd.arg("-oLogLevel=VERBOSE");
        record::Recorder::new(
            &mut cmd,
            parsed,
            store.clone(),
            state_file_path.clone(),
            matched_host.as_ref().map(|h| h.credential_key()),
            record_passwords,
            proxied,
        )
    });
    cmd.args(&final_args)
        .stdin(Stdio::inherit())
        .stdout(Stdio::inherit())
        .stderr(Stdio::piped())
        .env("SSH_ASKPASS", &askpass_exe)
        .env("SSH_ASKPASS_REQUIRE", "force")
        .env(ENV_ASKPASS_MODE, "1")
        .env_remove(ENV_ORIG_ASKPASS)
        .env(ENV_STATE_FILE, &state_file_path);

    if let Some(ref orig) = orig_askpass {
        cmd.env(ENV_ORIG_ASKPASS, orig);
    }

    // Older OpenSSH (< 8.4) only invokes SSH_ASKPASS when DISPLAY is non-empty.
    if env::var("DISPLAY").map_or(true, |v| v.is_empty()) {
        cmd.env("DISPLAY", "ssh-keeper:0");
    }

    let mut child = cmd
        .spawn()
        .with_context(|| format!("failed to execute {}", real_ssh.display()))?;
    let stderr = child
        .stderr
        .take()
        .context("Missing SSH diagnostic stream")?;
    let (tx, rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let mut worker = None;
        let outcome = diagnostics::relay(stderr, std::io::stderr(), recorder, &mut worker);
        let _ = tx.send((outcome, worker));
    });
    let status = child.wait()?;
    // A backgrounded SSH process may keep its inherited pipe open.
    if let Ok((outcome, worker)) = rx.recv_timeout(std::time::Duration::from_secs(1)) {
        if let Some(worker) = worker {
            let _ = worker.join();
        }
        if let Ok(Some(failure)) = outcome {
            if status.code() == Some(255) {
                match failure {
                    diagnostics::Failure::Denied(identity) => {
                        if let Err(err) =
                            askpass::record_denial(&state_file_path, &store, &identity)
                        {
                            eprintln!("[ssh-keeper] Could not update autofill status: {err}");
                        }
                    }
                    diagnostics::Failure::Other(message) => eprintln!("[ssh-keeper] {message}"),
                }
            }
        }
    }
    if let Err(err) = askpass::release(&state_file_path, &store) {
        eprintln!("[ssh-keeper] Could not release login status: {err}");
    }
    drop(state_file);
    Ok(status.code().unwrap_or(1))
}

/// Keep askpass on the same executable as its SSH session. Use the short
/// Windows path where available, avoiding a shared, replaceable temp copy.
#[cfg(windows)]
fn ensure_space_free_askpass_path(self_exe: &Path, _store: &ConfigStore) -> PathBuf {
    use std::os::windows::ffi::{OsStrExt, OsStringExt};
    use windows_sys::Win32::Storage::FileSystem::GetShortPathNameW;
    if !self_exe.to_string_lossy().contains(' ') {
        return self_exe.to_owned();
    }
    let long: Vec<_> = self_exe.as_os_str().encode_wide().chain([0]).collect();
    let mut short = vec![0u16; 32768];
    // Both buffers remain valid and the input has a terminating NUL.
    let len = unsafe { GetShortPathNameW(long.as_ptr(), short.as_mut_ptr(), short.len() as u32) }
        as usize;
    if len == 0 || len >= short.len() {
        return self_exe.to_owned();
    }
    PathBuf::from(std::ffi::OsString::from_wide(&short[..len]))
}

#[cfg(not(windows))]
fn ensure_space_free_askpass_path(self_exe: &Path, store: &ConfigStore) -> PathBuf {
    if !self_exe.to_string_lossy().contains(' ') {
        return self_exe.to_path_buf();
    }
    let bin_name = "ssh-keeper-proxy";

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

    let self_canon = env::current_exe()
        .ok()
        .and_then(|p| fs::canonicalize(p).ok());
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
