//! Embed the staged, signed-update payload instead of installing a sidecar
//! that Windows Setup would need to replace while remote sessions use it.
use ssh_keeper_core::{proxy, vscode::default_vscode_settings_path, ConfigStore};
use std::{
    env, os::windows::process::CommandExt, path::PathBuf, process::Command, sync::OnceLock,
    time::Duration,
};

const PAYLOAD: &[u8] = include_bytes!(concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/binaries/ssh-keeper-proxy-",
    env!("TAURI_ENV_TARGET_TRIPLE"),
    ".exe"
));

static ACTIVE: OnceLock<Result<proxy::Activation, String>> = OnceLock::new();

fn prepare() -> Result<proxy::Activation, String> {
    let store = ConfigStore::default_store().map_err(|e| e.to_string())?;
    let settings = default_vscode_settings_path().map_err(|e| e.to_string())?;
    let mut legacy = vec![
        store.config_dir().join("ssh-keeper-proxy.exe"),
        env::temp_dir().join("ssh-keeper/ssh-keeper-proxy.exe"),
    ];
    if let Ok(exe) = env::current_exe() {
        legacy.push(exe.with_file_name("ssh-keeper-proxy.exe"));
        legacy.push(exe.with_file_name("ssh-keeper-wrap.exe"));
    }
    let version = env!("CARGO_PKG_VERSION");
    let activation = proxy::activate(&store, PAYLOAD, version, &settings, &legacy, |path| {
        let output = Command::new(path)
            .arg("--ssh-keeper-proxy-version")
            .creation_flags(0x08000000)
            .output()?;
        if !output.status.success() || String::from_utf8_lossy(&output.stdout).trim() != version {
            return Err(std::io::Error::other("SSH proxy version check failed").into());
        }
        Ok(())
    })
    .map_err(|e| format!("Could not prepare the Windows SSH proxy. {e:#}"))?;
    if activation.pending_cleanup {
        std::thread::spawn(move || {
            while let Ok(true) = proxy::cleanup(&store, &settings) {
                std::thread::sleep(Duration::from_secs(60));
            }
        });
    }
    Ok(activation)
}

pub fn path() -> Result<PathBuf, String> {
    ACTIVE
        .get_or_init(prepare)
        .as_ref()
        .map(|a| a.path.clone())
        .map_err(Clone::clone)
}

fn warning() -> Option<String> {
    match ACTIVE.get_or_init(prepare) {
        Ok(a) => a.warning.clone(),
        Err(err) => Some(err.clone()),
    }
}

// Evaluate once per GUI launch. A dashboard refresh during installation must
// never consume a pending target written by the current process.
pub fn verify_installation(store: &ConfigStore) -> Result<bool, String> {
    use std::sync::atomic::{AtomicBool, Ordering};
    use tauri::utils::{config::BundleType, platform::bundle_type};
    static RESULT: OnceLock<Result<bool, String>> = OnceLock::new();
    static SHOWN: AtomicBool = AtomicBool::new(false);
    let verified = RESULT
        .get_or_init(|| {
            let receipt = if matches!(bundle_type(), Some(BundleType::Nsis)) {
                Some(
                    env::current_exe()
                        .map_err(|e| e.to_string())?
                        .with_file_name("ssh-keeper-installed.version"),
                )
            } else {
                None
            };
            crate::update_status::verify(
                store.config_dir(),
                env!("CARGO_PKG_VERSION"),
                receipt.as_deref(),
                warning(),
            )
        })
        .clone()?;
    Ok(verified && !SHOWN.swap(true, Ordering::Relaxed))
}
