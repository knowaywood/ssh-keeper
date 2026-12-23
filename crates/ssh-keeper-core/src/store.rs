use std::fs;
use std::path::{Path, PathBuf};

use anyhow::{Context, Result};
use chrono::Utc;
use directories::ProjectDirs;

use crate::model::{AppSettings, AppState, HostProfile};
use crate::ssh_config::{parse_ssh_config_hosts, sync_ssh_config};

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

    pub(crate) fn save(&self, state: &AppState) -> Result<()> {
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

    /// Serialize the snapshot and SSH write with edits and backup merges.
    pub fn sync_hosts(&self, path: &Path) -> Result<usize> {
        let _lock = self.lock("config.lock")?;
        let state = self.load()?;
        sync_ssh_config(path, &state.hosts, &state.settings.default_keepalive)?;
        Ok(state.hosts.len())
    }

    /// Repair missing aliases from older imports without rewriting a working config on launch.
    pub fn host_for_launch(&self, alias: &str, path: &Path) -> Result<HostProfile> {
        let _lock = self.lock("config.lock")?;
        let state = self.load()?;
        let host = state
            .hosts
            .iter()
            .find(|host| host.alias == alias)
            .with_context(|| format!("Host not found: {alias}"))?;
        let configured = match fs::read_to_string(path) {
            Ok(text) => parse_ssh_config_hosts(&text)
                .iter()
                .any(|existing| existing.alias.eq_ignore_ascii_case(alias)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => false,
            Err(e) => return Err(e).with_context(|| format!("Cannot read {}", path.display())),
        };
        if !configured {
            sync_ssh_config(path, &state.hosts, &state.settings.default_keepalive)
                .with_context(|| format!("Could not sync {alias} to {}", path.display()))?;
        }
        Ok(host.clone())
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
    pub fn record_first_login(&self, mut profile: HostProfile, password: &str) -> Result<()> {
        let _lock = self.lock("config.lock")?;
        let mut state = self.load()?;
        let key = profile.credential_key();
        if !state.settings.auto_record_passwords {
            return Ok(());
        }
        // Direct logins use the address as their initial alias. Keep the first
        // account's default intact when another account uses that address.
        let taken = |alias: &str| {
            state
                .hosts
                .iter()
                .any(|h| h.alias.eq_ignore_ascii_case(alias) && h.credential_key() != key)
        };
        if taken(&profile.alias) {
            if !profile.alias.eq_ignore_ascii_case(&profile.hostname)
                || state.hosts.iter().any(|h| {
                    h.alias.eq_ignore_ascii_case(&profile.alias)
                        && !h.hostname.eq_ignore_ascii_case(&profile.hostname)
                })
            {
                return Ok(());
            }
            let base = format!("{}-{}-{}", profile.user, profile.hostname, profile.port);
            profile.alias = base.clone();
            let mut suffix = 2;
            while taken(&profile.alias) {
                profile.alias = format!("{base}-{suffix}");
                suffix += 1;
            }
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
        // OpenSSH resolves the alias first, then applies explicit user/port
        // overrides. Never redirect an alias to an unrelated literal host.
        let mut aliases = state
            .hosts
            .iter()
            .filter(|h| h.alias.eq_ignore_ascii_case(hostname));
        let alias = aliases.next();
        if let Some(default) = alias {
            if aliases.any(|h| h.credential_key() != default.credential_key()) {
                return Ok(None);
            }
            if user.is_none_or(|u| u == default.user) && port.is_none_or(|p| p == default.port) {
                return Ok(Some(default.clone()));
            }
        }
        let hostname = alias.map_or(hostname, |h| h.hostname.as_str());
        let user = user.or_else(|| alias.map(|h| h.user.as_str()));
        let port = port.unwrap_or_else(|| alias.map_or(22, |h| h.port));
        let mut candidates = state.hosts.iter().filter(|h| {
            h.hostname.eq_ignore_ascii_case(hostname)
                && h.port == port
                && user.is_none_or(|u| h.user == u)
        });
        let Some(first) = candidates.next() else {
            return Ok(None);
        };
        if candidates.any(|h| h.credential_key() != first.credential_key()) {
            return Ok(None);
        }
        Ok(Some(first.clone()))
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
