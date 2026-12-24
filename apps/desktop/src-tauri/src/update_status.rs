//! Track an in-app Windows update across the installer process and restart.
use semver::Version;
use std::{fs, io::Write, path::Path};

const PENDING: &str = "pending-update.version";

pub fn record(dir: &Path, target: &str) -> Result<(), String> {
    let target = Version::parse(target).map_err(|e| e.to_string())?;
    let write = || -> std::io::Result<()> {
        fs::create_dir_all(dir)?;
        let mut tmp = tempfile::NamedTempFile::new_in(dir)?;
        write!(tmp, "{target}")?;
        tmp.as_file().sync_all()?;
        tmp.persist(dir.join(PENDING))?;
        Ok(())
    };
    write().map_err(|e| format!("Cannot record the update target. {e}"))
}

/// Only consume a pending update after every applicable check passes.
/// A later manual upgrade supersedes an older interrupted attempt.
pub fn verify(
    dir: &Path,
    running: &str,
    receipt: Option<&Path>,
    proxy_warning: Option<String>,
) -> Result<bool, String> {
    let pending = dir.join(PENDING);
    let target = match fs::read_to_string(&pending) {
        Ok(raw) => Some(Version::parse(raw.trim()).map_err(|_| "Invalid pending update version")?),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
        Err(e) => return Err(format!("Could not read the pending update. {e}")),
    };
    let current = Version::parse(running).map_err(|e| e.to_string())?;
    if let Some(expected) = &target {
        if current < *expected {
            return Err(format!("Update to v{expected} did not finish. Running v{current}. Check for updates to retry."));
        }
    }
    if let Some(path) = receipt {
        if !fs::read_to_string(path).is_ok_and(|s| s.trim() == running) {
            return Err(format!("Setup did not confirm v{running}. Run the Windows setup EXE again to finish installation."));
        }
    }
    if let Some(warning) = proxy_warning {
        return Err(format!(
            "Installation check failed. {warning} Restart SSH Keeper to retry."
        ));
    }
    if let Some(expected) = target {
        fs::remove_file(pending).map_err(|e| format!("Could not clear the pending update. {e}"))?;
        return Ok(expected == current);
    }
    Ok(false)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn interrupted_install_and_failed_probe_cannot_report_success() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        let receipt = dir.join("receipt");
        record(dir, "1.2.0").unwrap();
        fs::write(&receipt, "1.1.0").unwrap();
        assert!(verify(dir, "1.1.0", Some(&receipt), None).is_err());
        assert!(verify(dir, "1.2.0", Some(&receipt), None).is_err());
        fs::write(&receipt, "1.2.0").unwrap();
        assert!(verify(dir, "1.2.0", Some(&receipt), Some("old proxy".into())).is_err());
        assert!(verify(dir, "1.2.0", Some(&receipt), None).unwrap());
        assert!(!verify(dir, "1.2.0", Some(&receipt), None).unwrap());
    }

    #[test]
    fn missing_receipt_blocks_manual_nsis_install_and_newer_msi_supersedes_pending() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        assert!(verify(dir, "1.1.0", Some(&dir.join("missing")), None).is_err());
        record(dir, "1.2.0").unwrap();
        assert!(!verify(dir, "1.3.0", None, None).unwrap());
        assert!(!dir.join(PENDING).exists());
    }
}
