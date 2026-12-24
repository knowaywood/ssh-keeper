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

    /// Import each new alias once, using the same case rules as the editor.
    pub fn import_new_hosts(&self, content: &str) -> Result<usize> {
        let _lock = self.lock("config.lock")?;
        let mut state = self.load()?;
        let mut taken: std::collections::HashSet<_> = state
            .hosts
            .iter()
            .map(|host| host.alias.to_ascii_lowercase())
            .collect();
        let before = state.hosts.len();
        state.hosts.extend(
            parse_ssh_config_hosts(content)
                .into_iter()
                .filter(|host| taken.insert(host.alias.to_ascii_lowercase())),
        );
        let added = state.hosts.len() - before;
        if added > 0 {
            self.save(&state)?;
        }
        Ok(added)
    }

    pub fn upsert_host(&self, profile: HostProfile) -> Result<HostProfile> {
        let _lock = self.lock("config.lock")?;
        let mut state = self.load()?;
        let index = state.hosts.iter().position(|h| h.alias == profile.alias);
        self.write_host(&mut state, index, profile)
    }

    /// The editor supplies the original alias for edits and None for new hosts.
    pub fn save_host_edit(
        &self,
        original: Option<&str>,
        profile: HostProfile,
    ) -> Result<HostProfile> {
        let _lock = self.lock("config.lock")?;
        let mut state = self.load()?;
        let index = original
            .map(|alias| {
                state
                    .hosts
                    .iter()
                    .position(|h| h.alias == alias)
                    .context("Host no longer exists. Refresh the host list.")
            })
            .transpose()?;

        if original != Some(profile.alias.as_str()) {
            anyhow::ensure!(
                crate::ssh_config::valid_config_token(&profile.alias)
                    && !profile.alias.contains([',', '@', '=', '\\']),
                "Enter a single SSH alias without spaces, wildcards or special characters."
            );
            anyhow::ensure!(
                !state
                    .hosts
                    .iter()
                    .enumerate()
                    .any(|(i, host)| Some(i) != index
                        && host.alias.eq_ignore_ascii_case(&profile.alias)),
                "This alias is already in use. Choose a different alias."
            );
            if let Some(old) = original {
                for host in &mut state.hosts {
                    if let Some(jump) = &mut host.proxy_jump {
                        let updated = rename_jump(jump, old, &profile.alias);
                        if updated != *jump {
                            *jump = updated;
                            host.updated_at = Utc::now();
                        }
                    }
                }
            }
        }
        self.write_host(&mut state, index, profile)
    }

    fn write_host(
        &self,
        state: &mut AppState,
        index: Option<usize>,
        mut profile: HostProfile,
    ) -> Result<HostProfile> {
        profile.updated_at = Utc::now();
        if let Some(i) = index {
            profile.created_at = state.hosts[i].created_at;
            state.hosts[i] = profile.clone();
        } else {
            profile.created_at = profile.updated_at;
            state.hosts.push(profile.clone());
        }
        self.save(state)?;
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

// Replace only the host component of each [user@]host[:port] hop.
fn rename_jump(jump: &str, old: &str, new: &str) -> String {
    map_jump(jump, |host| host.eq_ignore_ascii_case(old).then_some(new))
}

pub(crate) fn map_jump<'a>(
    jump: &str,
    mut replacement: impl FnMut(&str) -> Option<&'a str>,
) -> String {
    if jump.eq_ignore_ascii_case("none") {
        return jump.to_owned();
    }
    jump.split(',')
        .map(|hop| {
            let target = hop.strip_prefix("ssh://").unwrap_or(hop);
            let address = target.rsplit_once('@').map_or(target, |(_, addr)| addr);
            let host = address
                .rsplit_once(':')
                .filter(|(name, port)| !name.contains(':') && port.parse::<u16>().is_ok())
                .map_or(address, |(name, _)| name);
            if let Some(new) = replacement(host) {
                let prefix = &hop[..hop.len() - address.len()];
                format!("{prefix}{new}{}", &address[host.len()..])
            } else {
                hop.to_owned()
            }
        })
        .collect::<Vec<_>>()
        .join(",")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ssh_import_keeps_first_alias_and_never_replaces_existing_accounts() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let store = ConfigStore::with_dir(dir.path());
        let config = "Host Lab\n User alice\nHost lab\n User bob\n";
        assert_eq!(store.import_new_hosts(config)?, 1);
        assert_eq!(store.import_new_hosts("Host LAB\n User carol\n")?, 0);
        assert_eq!(store.load()?.hosts[0].user, "alice");
        Ok(())
    }

    #[test]
    fn rename_updates_managed_hosts_and_preserves_account() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let store = ConfigStore::with_dir(dir.path());
        let path = dir.path().join("ssh_config");
        fs::write(&path, "Host manual\n    HostName manual.example\n")?;
        let hosts = parse_ssh_config_hosts("Host relay\n HostName relay.example\n User alice\nHost db\n HostName db.example\n ProxyJump bob@RELAY:2222,relay-2\n");
        let relay = store.upsert_host(hosts[0].clone())?;
        store.upsert_host(hosts[1].clone())?;
        store.sync_hosts(&path)?;
        let mut edited = relay.clone();
        edited.alias = "gateway".into();
        edited.notes = Some("edited".into());
        store.save_host_edit(Some("relay"), edited)?;
        let saved = store.find_host_by_alias("gateway")?.unwrap();
        assert_eq!(saved.created_at, relay.created_at);
        assert_eq!(saved.credential_key(), relay.credential_key());
        assert_eq!(saved.notes.as_deref(), Some("edited"));
        assert!(store.find_host_by_alias("relay")?.is_none());
        assert_eq!(store.sync_hosts(&path)?, 2);
        let config = fs::read_to_string(path)?;
        assert!(config.contains("Host manual\n"));
        assert!(config.contains("Host gateway\n"));
        assert!(!config.contains("Host relay\n"));
        assert!(config.contains("ProxyJump bob@gateway:2222,relay-2"));
        Ok(())
    }

    #[test]
    fn editor_rejects_conflicts_and_stale_edits() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let store = ConfigStore::with_dir(dir.path());
        let mut host = parse_ssh_config_hosts("Host lab\n HostName lab.example\n").remove(0);
        store.save_host_edit(None, host.clone())?;
        host.alias = "Lab".into();
        assert!(store.save_host_edit(None, host.clone()).is_err());
        store.save_host_edit(Some("lab"), host.clone())?;
        host.alias = "other".into();
        assert!(store.save_host_edit(Some("lab"), host.clone()).is_err());
        store.save_host_edit(None, host.clone())?;
        let before = fs::read(store.config_file_path())?;
        for alias in ["OTHER", "other", "two hosts", "*", ""] {
            host.alias = alias.into();
            assert!(store.save_host_edit(Some("Lab"), host.clone()).is_err());
        }
        assert_eq!(before, fs::read(store.config_file_path())?);
        Ok(())
    }
}
