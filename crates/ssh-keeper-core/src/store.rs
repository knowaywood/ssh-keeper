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

    pub fn load(&self) -> Result<AppState> {
        let path = self.config_file_path();
        if !path.exists() {
            return Ok(AppState::default());
        }
        let raw = fs::read_to_string(&path)
            .with_context(|| format!("failed to read {}", path.display()))?;
        let state: AppState = serde_json::from_str(&raw)
            .with_context(|| format!("failed to parse {}", path.display()))?;
        Ok(state)
    }

    pub fn save(&self, state: &AppState) -> Result<()> {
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

    pub fn remove_host(&self, alias: &str) -> Result<Option<HostProfile>> {
        let mut state = self.load()?;
        let pos = state.hosts.iter().position(|h| h.alias == alias);
        let removed = pos.map(|idx| state.hosts.remove(idx));
        if removed.is_some() {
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
        // First try case-insensitive match on alias
        if let Some(h) = state
            .hosts
            .iter()
            .find(|h| h.alias.eq_ignore_ascii_case(hostname))
        {
            return Ok(Some(h.clone()));
        }
        // Then match by hostname + optional user + optional port
        let found = state.hosts.into_iter().find(|h| {
            h.hostname.eq_ignore_ascii_case(hostname)
                && user.map_or(true, |u| h.user == u)
                && port.map_or(true, |p| h.port == p)
        });
        Ok(found)
    }

    pub fn update_settings(&self, f: impl FnOnce(&mut AppSettings)) -> Result<AppSettings> {
        let mut state = self.load()?;
        f(&mut state.settings);
        let updated = state.settings.clone();
        self.save(&state)?;
        Ok(updated)
    }
}
