use std::fs;
use std::path::{Path, PathBuf};

use anyhow::{Context, Result};
use chrono::Utc;
use directories::ProjectDirs;

use crate::model::{AppSettings, AppState, HostProfile};

/// Manages persistent configuration (`config.json`) in the user's config directory.
#[derive(Debug, Clone)]
pub struct ConfigStore {
    config_dir: PathBuf,
}

impl ConfigStore {
    /// Resolve the default config directory.
    /// Honors `SSH_KEEPER_CONFIG_DIR` if set (useful for tests or portable installs).
    pub fn default_store() -> Result<Self> {
        if let Ok(custom) = std::env::var("SSH_KEEPER_CONFIG_DIR") {
            let dir = PathBuf::from(custom);
            return Ok(Self { config_dir: dir });
        }

        let proj = ProjectDirs::from("io", "ssh-keeper", "ssh-keeper")
            .context("unable to determine user configuration directory")?;
        Ok(Self {
            config_dir: proj.config_dir().to_path_buf(),
        })
    }

    /// Create a store rooted at an explicit directory.
    pub fn with_dir(dir: impl Into<PathBuf>) -> Self {
        Self {
            config_dir: dir.into(),
        }
    }

    pub fn config_dir(&self) -> &Path {
        &self.config_dir
    }

    pub fn config_file_path(&self) -> PathBuf {
        self.config_dir.join("config.json")
    }

    pub fn vault_file_path(&self) -> PathBuf {
        self.config_dir.join("vault.enc")
    }

    pub fn vault_key_path(&self) -> PathBuf {
        self.config_dir.join("vault.key")
    }

    pub fn ensure_dir(&self) -> Result<()> {
        if !self.config_dir.exists() {
            fs::create_dir_all(&self.config_dir).with_context(|| {
                format!(
                    "failed to create config directory {}",
                    self.config_dir.display()
                )
            })?;
        }
        Ok(())
    }

    pub(crate) fn lock(&self, name: &str) -> Result<fs::File> {
        self.ensure_dir()?;
        let file = fs::File::options()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(self.config_dir.join(name))?;
        file.lock()?;
        Ok(file)
    }

    pub fn load(&self) -> Result<AppState> {
        let path = self.config_file_path();
        if !path.try_exists()? {
            return Ok(AppState::default());
        }
        let raw = fs::read_to_string(&path)
            .with_context(|| format!("failed to read {}", path.display()))?;
        let state: AppState = serde_json::from_str(&raw)
            .with_context(|| format!("failed to parse {}", path.display()))?;
        Ok(state)
    }

    fn save(&self, state: &AppState) -> Result<()> {
        self.ensure_dir()?;
        let path = self.config_file_path();
        let tmp_path = self.config_dir.join("config.json.tmp");
        let serialized = serde_json::to_string_pretty(state)?;
        fs::write(&tmp_path, serialized)
            .with_context(|| format!("failed to write {}", tmp_path.display()))?;
        fs::rename(&tmp_path, &path)
            .with_context(|| format!("failed to atomically replace {}", path.display()))?;
        Ok(())
    }

    pub fn upsert_host(&self, mut profile: HostProfile) -> Result<HostProfile> {
        let _lock = self.lock("config.lock")?;
        let mut state = self.load()?;
        let now = Utc::now();
        profile.updated_at = now;

        if let Some(existing) = state.hosts.iter_mut().find(|h| h.alias == profile.alias) {
            profile.created_at = existing.created_at;
            *existing = profile.clone();
        } else {
            profile.created_at = now;
            state.hosts.push(profile.clone());
        }

        self.save(&state)?;
        Ok(profile)
    }

    /// Serialize alias checks with manual edits and never replace existing credentials.
    pub fn record_first_login(&self, profile: HostProfile, password: &str) -> Result<()> {
        let _lock = self.lock("config.lock")?;
        let mut state = self.load()?;
        let key = profile.credential_key();
        if !state.settings.auto_record_passwords
            || state
                .hosts
                .iter()
                .any(|h| h.alias.eq_ignore_ascii_case(&profile.alias) && h.credential_key() != key)
        {
            return Ok(());
        }
        let vault = crate::PasswordVault::new(self.clone(), state.settings.vault_backend);
        if vault.insert_password(&key, password)?
            && !state.hosts.iter().any(|h| h.credential_key() == key)
        {
            state.hosts.push(profile);
            self.save(&state)
                .context("Password saved, but could not add host")?;
        }
        Ok(())
    }

    pub fn update_after_confirmation(
        &self,
        key: &str,
        password: &str,
        revision: u64,
        backend: crate::VaultBackendMode,
    ) -> Result<()> {
        let _lock = self.lock("config.lock")?;
        let state = self.load()?;
        anyhow::ensure!(
            state.settings.auto_record_passwords
                && state.settings.vault_backend == backend
                && state.hosts.iter().any(|h| h.credential_key() == key),
            "Host or settings changed during login. Update skipped."
        );
        crate::PasswordVault::new(self.clone(), backend).replace_paused(key, password, revision)
    }

    pub fn remove_host(&self, alias: &str) -> Result<Option<HostProfile>> {
        let _lock = self.lock("config.lock")?;
        let mut state = self.load()?;
        let pos = state.hosts.iter().position(|h| h.alias == alias);
        let removed = pos.map(|idx| state.hosts.remove(idx));
        if let Some(host) = &removed {
            let key = host.credential_key();
            if !state.hosts.iter().any(|h| h.credential_key() == key) {
                crate::PasswordVault::new(self.clone(), state.settings.vault_backend)
                    .delete_password(&key)?;
            }
            self.save(&state)?;
        }
        Ok(removed)
    }

    pub fn find_host_by_alias(&self, alias: &str) -> Result<Option<HostProfile>> {
        let state = self.load()?;
        Ok(state.hosts.into_iter().find(|h| h.alias == alias))
    }

    pub fn find_host_by_target(
        &self,
        hostname: &str,
        user: Option<&str>,
        port: Option<u16>,
    ) -> Result<Option<HostProfile>> {
        let state = self.load()?;
        let matches_identity =
            |h: &HostProfile| user.is_none_or(|u| h.user == u) && port.is_none_or(|p| h.port == p);
        let alias = state
            .hosts
            .iter()
            .any(|h| h.alias.eq_ignore_ascii_case(hostname));
        let mut candidates = state.hosts.into_iter().filter(|h| {
            matches_identity(h)
                && if alias {
                    h.alias.eq_ignore_ascii_case(hostname)
                } else {
                    h.hostname.eq_ignore_ascii_case(hostname) && h.port == port.unwrap_or(22)
                }
        });
        let Some(first) = candidates.next() else {
            return Ok(None);
        };
        if candidates.any(|h| h.credential_key() != first.credential_key()) {
            return Ok(None);
        }
        Ok(Some(first))
    }

    pub fn update_settings(&self, f: impl FnOnce(&mut AppSettings)) -> Result<AppSettings> {
        let _lock = self.lock("config.lock")?;
        let mut state = self.load()?;
        f(&mut state.settings);
        let updated = state.settings.clone();
        self.save(&state)?;
        Ok(updated)
    }
}
