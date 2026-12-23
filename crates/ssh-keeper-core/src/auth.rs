//! Coordination between independent SSH_ASKPASS invocations. No passwords,
//! prompt contents or password-derived material are written here.
use std::fs::{self, File};
use std::path::PathBuf;

use anyhow::{Context, Result};
use chrono::Utc;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::ConfigStore;

#[derive(Default, Serialize, Deserialize)]
struct Status {
    revision: u64,
    paused: bool,
    quiet_until: i64,
    #[serde(default)]
    active: Option<(u64, i64)>,
}

pub struct AuthGate {
    lock: File,
    path: PathBuf,
    status: Status,
}

fn path(store: &ConfigStore, key: &str) -> PathBuf {
    store
        .config_dir()
        .join("auth")
        .join(format!("{:x}.json", Sha256::digest(key)))
}

fn read(path: &std::path::Path) -> Result<Status> {
    match fs::read(path) {
        Ok(data) => Ok(serde_json::from_slice(&data)?),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Status::default()),
        Err(e) => Err(e.into()),
    }
}

impl Drop for AuthGate {
    fn drop(&mut self) {
        // A concurrent process spawn may briefly inherit the open file description.
        let _ = self.lock.unlock();
    }
}

impl AuthGate {
    pub fn paused(store: &ConfigStore, key: &str) -> Result<bool> {
        Ok(read(&path(store, key))?.paused)
    }

    pub fn acquire(store: &ConfigStore, key: &str) -> Result<Self> {
        let path = path(store, key);
        fs::create_dir_all(path.parent().unwrap())?;
        let lock = File::options()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .open(path.with_extension("lock"))?;
        lock.try_lock()
            .context("Another login or password change is in progress")?;
        let status = read(&path)?;
        Ok(Self { lock, path, status })
    }

    fn save(&self) -> Result<()> {
        let tmp = self.path.with_extension("tmp");
        fs::write(&tmp, serde_json::to_vec(&self.status)?)?;
        fs::rename(tmp, &self.path)?;
        Ok(())
    }

    pub fn revision(&self) -> u64 {
        self.status.revision
    }
    pub fn is_paused(&self) -> bool {
        self.status.paused
    }
    pub fn quiet(&self) -> bool {
        self.status.quiet_until > Utc::now().timestamp()
    }

    // One in-flight submission per credential. Expire after a crashed wrapper.
    pub fn begin(&mut self, session: u64) -> Result<()> {
        let now = Utc::now().timestamp();
        anyhow::ensure!(
            !self
                .status
                .active
                .is_some_and(|(id, until)| id != session && until > now),
            "Another SSH session is authenticating. Wait for it to finish."
        );
        self.status.active = Some((session, now + 60));
        self.save()
    }

    pub fn release(&mut self, session: u64) -> Result<()> {
        if self.status.active.is_some_and(|(id, _)| id == session) {
            self.status.active = None;
            self.save()?;
        }
        Ok(())
    }

    pub fn defer(&mut self, seconds: i64) -> Result<()> {
        self.status.quiet_until = Utc::now().timestamp() + seconds;
        self.save()
    }

    pub fn reject(&mut self, revision: u64) -> Result<()> {
        if self.status.revision == revision {
            self.status.paused = true;
            self.save()?;
        }
        Ok(())
    }

    pub(crate) fn changed(&mut self, paused: bool) -> Result<()> {
        self.status = Status {
            revision: rand::random(),
            paused,
            ..Default::default()
        };
        self.save()
            .context("Credential changed, but could not reset autofill status")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pauses_are_scoped_and_old_sessions_cannot_pause_new_passwords() {
        let dir = tempfile::tempdir().unwrap();
        let store = ConfigStore::with_dir(dir.path());
        let mut gate = AuthGate::acquire(&store, "a@host:22").unwrap();
        assert!(AuthGate::acquire(&store, "a@host:22").is_err());
        let old = gate.revision();
        gate.reject(old).unwrap();
        gate.defer(30).unwrap();
        drop(gate);
        assert!(!AuthGate::paused(&store, "a@host:23").unwrap());
        let mut gate = AuthGate::acquire(&store, "a@host:22").unwrap();
        assert!(gate.is_paused() && gate.quiet());
        gate.changed(false).unwrap();
        gate.reject(old).unwrap();
        assert!(!gate.is_paused() && !gate.quiet());
    }
}
