//! Windows runtime proxies live outside the install tree. Only a verified,
//! fully written executable can become the active version.
use crate::{vscode, ConfigStore};
use anyhow::{ensure, Context, Result};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    fs,
    io::Write,
    path::{Path, PathBuf},
};

const EXE: &str = "ssh-keeper-proxy.exe";

#[derive(Clone, Serialize, Deserialize, PartialEq)]
struct Build {
    version: String,
    sha256: String,
}

impl Build {
    fn path(&self, root: &Path) -> Result<PathBuf> {
        ensure!(
            !self.version.is_empty()
                && self.version.starts_with(|c: char| c.is_ascii_digit())
                && self
                    .version
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || b".-+".contains(&c))
                && self.sha256.len() == 64
                && self.sha256.bytes().all(|c| c.is_ascii_hexdigit()),
            "Invalid proxy build"
        );
        // Different rebuilds of the same version must never overwrite one another.
        let dir = root.join(format!("{}-{}", self.version, &self.sha256[..16]));
        ensure!(!dir.is_symlink(), "Unexpected proxy directory link");
        let path = dir.join(EXE);
        ensure!(!path.is_symlink(), "Unexpected proxy file link");
        Ok(path)
    }

    fn matches(&self, path: &Path) -> bool {
        fs::read(path).is_ok_and(|data| format!("{:x}", Sha256::digest(data)) == self.sha256)
    }
}

#[derive(Serialize, Deserialize)]
struct State {
    current: Build,
    retired: Vec<Build>,
}

fn atomic_write(path: &Path, data: &[u8]) -> Result<()> {
    let mut file =
        tempfile::NamedTempFile::new_in(path.parent().context("Missing proxy directory")?)?;
    file.write_all(data)?;
    file.as_file().sync_all()?;
    file.persist(path)?;
    Ok(())
}

fn read_state(root: &Path) -> Result<Option<State>> {
    match fs::read(root.join("current.json")) {
        Ok(data) => Ok(Some(serde_json::from_slice(&data)?)),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e.into()),
    }
}

fn save_state(root: &Path, state: &State) -> Result<()> {
    atomic_write(
        &root.join("current.json"),
        &serde_json::to_vec_pretty(state)?,
    )
}

pub struct Activation {
    pub path: PathBuf,
    pub warning: Option<String>,
    pub pending_cleanup: bool,
}

pub fn activate(
    store: &ConfigStore,
    payload: &[u8],
    version: &str,
    settings: &Path,
    legacy: &[PathBuf],
    probe: impl FnOnce(&Path) -> Result<()>,
) -> Result<Activation> {
    let _guard = store.lock("proxy.lock")?;
    let root = store.config_dir().join("proxy");
    fs::create_dir_all(&root)?;
    ensure!(!root.is_symlink(), "Unexpected proxy root link");
    let old = read_state(&root)?;
    let build = Build {
        version: version.into(),
        sha256: format!("{:x}", Sha256::digest(payload)),
    };
    let path = build.path(&root)?;
    let new_file = !path.exists();
    let staged = (|| -> Result<State> {
        let intact = build.matches(&path);
        if !intact {
            fs::create_dir_all(path.parent().unwrap())?;
            atomic_write(&path, payload)?;
            ensure!(build.matches(&path), "Proxy copy failed verification");
        }
        let changed = old.as_ref().is_none_or(|state| state.current != build);
        // A previously verified copy can still fail to launch after a restart.
        probe(&path)?;
        let mut retired = old
            .as_ref()
            .map_or_else(Vec::new, |state| state.retired.clone());
        retired.retain(|item| *item != build);
        if let Some(prev) = old.as_ref().filter(|_| changed) {
            retired.push(prev.current.clone());
        }
        let state = State {
            current: build.clone(),
            retired,
        };
        if changed {
            save_state(&root, &state)?;
        }
        Ok(state)
    })();

    let state = match staged {
        Ok(state) => state,
        Err(error) => {
            if new_file && build.matches(&path) {
                let _ = fs::remove_file(&path);
                let _ = fs::remove_dir(path.parent().unwrap());
            }
            if let Some(old) = &old {
                let previous = old.current.path(&root)?;
                if old.current != build && old.current.matches(&previous) {
                    return Ok(Activation {
                        path: previous,
                        warning: Some(format!("Using the previous SSH proxy. {error:#}")),
                        pending_cleanup: false,
                    });
                }
            }
            return Err(error);
        }
    };

    // A failed settings write leaves the old path usable. Retry on next start.
    let migrate = (|| -> Result<()> {
        let Some(cur) = vscode::get_vscode_ssh_path(settings)? else {
            return Ok(());
        };
        let bound = Path::new(&cur);
        let managed = legacy.iter().any(|p| same_path(p, bound))
            || state
                .retired
                .iter()
                .any(|item| item.path(&root).is_ok_and(|p| same_path(&p, bound)));
        if managed && !same_path(&path, bound) {
            vscode::migrate_binding(settings, &cur, &path)?;
        }
        Ok(())
    })();
    let warning = migrate
        .err()
        .map(|e| format!("Could not migrate VS Code SSH settings. {e:#}"));
    Ok(Activation {
        path,
        pending_cleanup: warning.is_none() && !state.retired.is_empty(),
        warning,
    })
}

fn same_path(a: &Path, b: &Path) -> bool {
    a == b
        || a.to_string_lossy()
            .replace('/', "\\")
            .eq_ignore_ascii_case(&b.to_string_lossy().replace('/', "\\"))
}

/// Return true while old sessions still hold a proxy. Never remove arbitrary
/// directory contents or a file that changed since SSH Keeper installed it.
pub fn cleanup(store: &ConfigStore, settings: &Path) -> Result<bool> {
    let _guard = store.lock("proxy.lock")?;
    let root = store.config_dir().join("proxy");
    ensure!(!root.is_symlink(), "Unexpected proxy root link");
    let Some(mut state) = read_state(&root)? else {
        return Ok(false);
    };
    let current = state.current.path(&root)?;
    ensure!(state.current.matches(&current), "Active proxy unavailable");
    let bound = vscode::get_vscode_ssh_path(settings)?;
    let count = state.retired.len();
    let mut busy = false;
    state.retired.retain(|build| {
        let Ok(path) = build.path(&root) else {
            return false;
        };
        if same_path(&path, &current) || !path.exists() {
            return false;
        }
        if bound
            .as_deref()
            .is_some_and(|p| same_path(&path, Path::new(p)))
        {
            return true;
        }
        // A loaded executable cannot be opened for writing on Windows.
        let Ok(file) = fs::OpenOptions::new().write(true).open(&path) else {
            busy = true;
            return true;
        };
        if file.try_lock().is_err() {
            busy = true;
            return true;
        }
        drop(file);
        if !build.matches(&path) {
            return false;
        }
        if fs::remove_file(&path).is_err() {
            busy = true;
            return true;
        }
        let _ = fs::remove_dir(path.parent().unwrap());
        false
    });
    if count != state.retired.len() {
        save_state(&root, &state)?;
    }
    Ok(busy)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn migrate_then_wait_for_old_session() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let store = ConfigStore::with_dir(dir.path());
        let settings = dir.path().join("settings.json");
        let legacy = [dir.path().join("SSH Keeper").join(EXE)];
        let render = |binding: &Path| -> Result<String> {
            Ok(format!(
                "{{// 中文\n\"other\":{},/*注*/\"arr\":[1,],\"remote.SSH.path\":{},}}",
                serde_json::to_string(&legacy[0])?,
                serde_json::to_string(binding)?
            ))
        };
        let original = render(&legacy[0])?;
        fs::write(&settings, &original)?;
        let a = activate(&store, b"old", "1", &settings, &legacy, |_| Ok(()))?;
        assert!(a.warning.is_none());
        let session = fs::File::open(&a.path)?;
        session.lock_shared()?;
        let extra = a.path.with_file_name("keep.txt");
        fs::write(&extra, b"keep")?;
        let b = activate(&store, b"new", "1", &settings, &legacy, |_| Ok(()))?;
        assert!(b.pending_cleanup);
        assert_ne!(a.path, b.path);
        let expected = render(&b.path)?;
        assert_eq!(fs::read_to_string(&settings)?, expected);
        assert!(cleanup(&store, &settings)?);
        assert!(a.path.exists());
        drop(session);
        assert!(!cleanup(&store, &settings)?);
        assert!(!a.path.exists());
        assert!(extra.exists());
        assert_eq!(fs::read(b.path)?, b"new");
        Ok(())
    }

    #[test]
    fn failed_probe_keeps_previous_build_and_custom_settings() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let store = ConfigStore::with_dir(dir.path());
        let settings = dir.path().join("settings.json");
        let custom = r#"{"remote.SSH.path":"other/ssh-keeper-proxy.exe"}"#;
        fs::write(&settings, custom)?;
        let a = activate(&store, b"good", "1", &settings, &[], |_| Ok(()))?;
        let b = activate(&store, b"bad", "2", &settings, &[], |_| {
            anyhow::bail!("probe failed")
        })?;
        assert_eq!(a.path, b.path);
        assert!(b.warning.unwrap().contains("probe failed"));
        let c = activate(&store, b"good", "1", &settings, &[], |_| {
            anyhow::bail!("launch blocked")
        });
        assert!(c.is_err());
        assert!(a.path.exists());
        assert_eq!(fs::read_to_string(settings)?, custom);
        Ok(())
    }

    #[test]
    fn retry_failed_settings_migration_before_cleanup() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let store = ConfigStore::with_dir(dir.path());
        let settings = dir.path().join("settings.json");
        let old = activate(&store, b"old", "1", &settings, &[], |_| Ok(()))?;
        fs::write(&settings, "{")?;
        let new = activate(&store, b"new", "2", &settings, &[], |_| Ok(()))?;
        assert!(new.warning.is_some() && !new.pending_cleanup);
        assert!(old.path.exists());
        fs::write(
            &settings,
            serde_json::json!({"remote.SSH.path":old.path}).to_string(),
        )?;
        let retry = activate(&store, b"new", "2", &settings, &[], |_| Ok(()))?;
        assert!(retry.pending_cleanup);
        assert_eq!(
            vscode::get_vscode_ssh_path(&settings)?.as_deref(),
            new.path.to_str()
        );
        Ok(())
    }
}

#[cfg(all(test, windows))]
mod windows_tests {
    use super::*;
    use std::process::{Command, Stdio};

    #[test]
    fn hold_image_until_eof() {
        if std::env::var_os("SSH_KEEPER_TEST_HOLD_IMAGE").is_some() {
            std::io::stdin().read_line(&mut String::new()).unwrap();
        }
    }

    #[test]
    fn running_executable_survives_upgrade() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let store = ConfigStore::with_dir(dir.path());
        let settings = dir.path().join("settings.json");
        let image = fs::read(std::env::current_exe()?)?;
        let previous = activate(&store, &image, "1", &settings, &[], |_| Ok(()))?;
        let mut session = Command::new(&previous.path)
            .args(["--exact", "proxy::windows_tests::hold_image_until_eof"])
            .env("SSH_KEEPER_TEST_HOLD_IMAGE", "1")
            .stdin(Stdio::piped())
            .spawn()?;
        let next = activate(&store, &image, "2", &settings, &[], |_| Ok(()))?;
        assert!(cleanup(&store, &settings)?);
        assert!(previous.path.exists() && next.path.exists());
        assert!(session.wait()?.success());
        assert!(!cleanup(&store, &settings)?);
        assert!(!previous.path.exists() && next.path.exists());
        Ok(())
    }
}
