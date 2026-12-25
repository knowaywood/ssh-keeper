//! Portable backups. Optional desktop migration data lives on the first encrypted entry.
use crate::{auth::AuthGate, verify_os_user, ConfigStore, HostProfile, PasswordVault};
use aes_gcm::{aead::Aead, Aes256Gcm, KeyInit, Nonce};
use anyhow::{anyhow, ensure, Context, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use ring::pbkdf2;
use serde::{Deserialize, Serialize};
use std::{collections::HashMap, num::NonZeroU32};
use zeroize::{Zeroize, Zeroizing};

#[cfg(test)]
mod certificate_tests;
mod keys;
mod migration;
use crate::store::map_jump;
use migration::Extras;
pub use migration::{Duplicate, ExportOptions, ImportOptions, Preview};

const PREFIX: &str = "SSH-KEEPER-1:";
const LIMIT: usize = 16 * 1024 * 1024;

#[derive(Serialize, Deserialize)]
struct Entry {
    host: HostProfile,
    password: Option<String>,
    paused: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    identity: Option<keys::Identity>,
    // Aliases can use different certificates with the same private key.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    certificate: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    desktop: Option<Extras>,
}

impl Entry {
    fn has_files(&self) -> bool {
        self.identity.is_some() || self.certificate.is_some()
    }
}

impl Drop for Entry {
    fn drop(&mut self) {
        self.password.zeroize();
    }
}

// V1: random 16-byte salt, 12-byte nonce, AES-GCM ciphertext with tag.
fn cipher(passphrase: &str, salt: &[u8]) -> Aes256Gcm {
    let mut key = Zeroizing::new([0u8; 32]);
    pbkdf2::derive(
        pbkdf2::PBKDF2_HMAC_SHA256,
        NonZeroU32::new(600_000).unwrap(),
        salt,
        passphrase.as_bytes(),
        &mut *key,
    );
    Aes256Gcm::new((&*key).into())
}

#[derive(Serialize, Deserialize)]
struct PlainBackup {
    format: String,
    entries: Vec<Entry>,
}
const PLAIN_FORMAT: &str = "SSH-KEEPER-PLAIN-1";

// Legacy plaintext fixtures for backwards-compatible import tests.
#[cfg(test)]
fn export_verified(
    store: &ConfigStore,
    verify: impl FnOnce(&str) -> Result<()>,
) -> Result<Zeroizing<Vec<u8>>> {
    verify("Export all SSH Keeper hosts and passwords to an unencrypted file")?;
    let backup = PlainBackup {
        format: PLAIN_FORMAT.into(),
        entries: read_entries(store)?,
    };
    let data = Zeroizing::new(serde_json::to_vec_pretty(&backup)?);
    ensure!(data.len() <= LIMIT, "Backup exceeds 16 MiB");
    Ok(data)
}

#[cfg(test)]
fn read_entries(store: &ConfigStore) -> Result<Vec<Entry>> {
    Ok(snapshot(store, true)?.0)
}

fn snapshot(store: &ConfigStore, passwords: bool) -> Result<(Vec<Entry>, crate::AppSettings)> {
    let _lock = store.lock("config.lock")?;
    let state = store.load()?;
    ensure!(!state.hosts.is_empty(), "No hosts to export");
    let vault = PasswordVault::new(store.clone(), state.settings.vault_backend);
    let mut aliases = std::collections::HashSet::new();
    for host in &state.hosts {
        validate(host)?;
        ensure!(
            aliases.insert(host.alias.to_ascii_lowercase()),
            "Duplicate alias '{}'. Rename one of the matching hosts before exporting.",
            host.alias
        );
    }
    let mut entries = Vec::new();
    for host in state.hosts {
        let key = host.credential_key();
        let gate = passwords
            .then(|| AuthGate::acquire(store, &key))
            .transpose()?;
        entries.push(Entry {
            host,
            password: if passwords {
                vault
                    .get_password(&key)
                    .context("Cannot read all saved passwords. Check the vault before exporting.")?
            } else {
                None
            },
            paused: gate.as_ref().is_some_and(|g| g.is_paused()),
            identity: None,
            certificate: None,
            desktop: None,
        });
    }
    Ok((entries, state.settings))
}

// Generate legacy fixtures for the encrypted Android and desktop import tests.
#[cfg(test)]
fn legacy_fixture(store: &ConfigStore, passphrase: &str) -> Result<String> {
    encrypt(&read_entries(store)?, passphrase)
}

/// Keep the portable V1 format so existing importers can use the generated code.
pub struct Migration {
    pub data: Zeroizing<Vec<u8>>,
    pub key_count: usize,
    pub recovery_code: Zeroizing<String>,
}

pub fn export_migration(store: &ConfigStore, options: &ExportOptions) -> Result<Migration> {
    migration_verified(store, &home_dir()?, options, verify_os_user)
}

fn migration_verified(
    store: &ConfigStore,
    home: &std::path::Path,
    options: &ExportOptions,
    verify: impl FnOnce(&str) -> Result<()>,
) -> Result<Migration> {
    let random = Zeroizing::new(rand::random::<[u8; 24]>());
    let recovery_code =
        Zeroizing::new(base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(random.as_slice()));
    let (text, key_count) = encrypted_verified(store, &recovery_code, home, options, verify)?;
    Ok(Migration {
        data: Zeroizing::new(text.into_bytes()),
        key_count,
        recovery_code,
    })
}

// A separate vault namespace, never an SSH credential (user@host:port).
// Bind the local code to this exact ciphertext, independently of the filename.
fn migration_key(data: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    format!("migration-v1-{:x}", Sha256::digest(data))
}

impl Migration {
    pub fn remember(&self, store: &ConfigStore) -> Result<()> {
        let vault = PasswordVault::new(store.clone(), store.load()?.settings.vault_backend);
        vault.set_password(&migration_key(&self.data), &self.recovery_code)?;
        Ok(())
    }
}

pub fn local_recovery_code(store: &ConfigStore, data: &str) -> Result<Option<String>> {
    unlock_verified(store, data, verify_os_user)
}

fn unlock_verified(
    store: &ConfigStore,
    data: &str,
    verify: impl FnOnce(&str) -> Result<()>,
) -> Result<Option<String>> {
    ensure!(
        data.starts_with(PREFIX) && data.len() <= LIMIT,
        "Invalid encrypted backup"
    );
    let vault = PasswordVault::new(store.clone(), store.load()?.settings.vault_backend);
    let key = migration_key(data.as_bytes());
    if !vault.presence_lookup()(&key)? {
        return Ok(None);
    }
    verify("Unlock this encrypted SSH Keeper backup on this device")?;
    vault.get_password(&key)
}

fn home_dir() -> Result<std::path::PathBuf> {
    Ok(directories::BaseDirs::new()
        .context("Cannot locate home directory")?
        .home_dir()
        .to_owned())
}

#[cfg(test)]
fn export_keys_verified(
    store: &ConfigStore,
    passphrase: &str,
    home: &std::path::Path,
    verify: impl FnOnce(&str) -> Result<()>,
) -> Result<(String, usize)> {
    encrypted_verified(
        store,
        passphrase,
        home,
        &ExportOptions {
            keys: true,
            ..Default::default()
        },
        verify,
    )
}

fn encrypted_verified(
    store: &ConfigStore,
    passphrase: &str,
    home: &std::path::Path,
    options: &ExportOptions,
    verify: impl FnOnce(&str) -> Result<()>,
) -> Result<(String, usize)> {
    ensure!(
        passphrase.trim().chars().count() >= 12,
        "Use at least 12 characters for the backup passphrase"
    );
    verify(if options.keys || options.defaults {
        "Export SSH hosts and private keys to an encrypted backup"
    } else {
        "Export SSH Keeper data to an encrypted backup"
    })?;
    let (mut entries, settings) = snapshot(store, !options.omit_passwords)?;
    let mut collector = keys::Collector::default();
    if options.keys {
        collector.collect(&mut entries, home)?;
    }
    entries[0].desktop = Some(Extras::collect(home, &settings, options, &mut collector)?);
    Ok((encrypt(&entries, passphrase)?, collector.count))
}

fn encrypt(entries: &[Entry], passphrase: &str) -> Result<String> {
    let bytes = Zeroizing::new(serde_json::to_vec(entries)?);
    ensure!(bytes.len() <= LIMIT, "Backup exceeds 16 MiB");
    let mut data = rand::random::<[u8; 28]>().to_vec();
    let ciphertext = cipher(passphrase, &data[..16])
        .encrypt(Nonce::from_slice(&data[16..]), bytes.as_slice())
        .map_err(|_| anyhow!("Backup encryption failed"))?;
    data.extend(ciphertext);
    let encoded = format!("{PREFIX}{}", STANDARD.encode(data));
    ensure!(encoded.len() <= LIMIT, "Backup exceeds 16 MiB");
    Ok(encoded)
}

fn validate(host: &HostProfile) -> Result<()> {
    use crate::ssh_config::valid_config_token as token;
    ensure!(
        host.port != 0
            && token(&host.alias)
            && token(&host.hostname)
            && token(&host.user)
            && host.proxy_jump.as_deref().is_none_or(token)
            && host
                .certificate_file
                .as_deref()
                .is_none_or(crate::ssh_config::valid_certificate_path)
            && host
                .identity_file
                .iter()
                .chain(&host.remote_path)
                .all(|p| !p.chars().any(char::is_control)),
        "Invalid host in backup. Check aliases, connection fields and paths."
    );
    Ok(())
}

pub fn import(store: &ConfigStore, encoded: &str, passphrase: &str) -> Result<String> {
    import_to(store, encoded, passphrase, &home_dir()?)
}

fn import_to(
    store: &ConfigStore,
    encoded: &str,
    passphrase: &str,
    home: &std::path::Path,
) -> Result<String> {
    merge(store, decode(encoded, passphrase)?, home)
}

fn decode(encoded: &str, passphrase: &str) -> Result<Vec<Entry>> {
    ensure!(encoded.len() <= LIMIT, "Backup exceeds 16 MiB");
    let entries = if encoded.starts_with(PREFIX) {
        decrypt(encoded, passphrase)?
    } else {
        let backup: PlainBackup =
            serde_json::from_str(encoded).map_err(|_| anyhow!("Invalid SSH Keeper backup"))?;
        ensure!(
            backup.format == PLAIN_FORMAT,
            "Unsupported SSH Keeper backup"
        );
        ensure!(
            backup
                .entries
                .iter()
                .all(|entry| !entry.has_files() && entry.desktop.is_none()),
            "Key files require an encrypted backup"
        );
        backup.entries
    };
    Ok(entries)
}

fn decrypt(encoded: &str, passphrase: &str) -> Result<Vec<Entry>> {
    let data = STANDARD
        .decode(
            encoded
                .strip_prefix(PREFIX)
                .context("Unsupported SSH Keeper backup")?,
        )
        .context("Invalid backup encoding")?;
    ensure!(data.len() >= 44, "Incomplete backup");
    let bytes = Zeroizing::new(
        cipher(passphrase, &data[..16])
            .decrypt(Nonce::from_slice(&data[16..28]), &data[28..])
            .map_err(|_| anyhow!("Incorrect backup passphrase or damaged backup"))?,
    );
    let entries: Vec<Entry> =
        serde_json::from_slice(&bytes).map_err(|_| anyhow!("Invalid backup contents"))?;
    Ok(entries)
}

pub fn preview(store: &ConfigStore, encoded: &str, passphrase: &str) -> Result<Preview> {
    preview_entries(store, &decode(encoded, passphrase)?, &home_dir()?)
}

fn preview_entries(
    store: &ConfigStore,
    entries: &[Entry],
    home: &std::path::Path,
) -> Result<Preview> {
    let _lock = store.lock("config.lock")?;
    let state = store.load()?;
    let actions = plan(entries, &state, home)?;
    let vault = PasswordVault::new(store.clone(), state.settings.vault_backend);
    summarize(&vault, &state, entries, &actions, home)
}

fn summarize(
    vault: &PasswordVault,
    state: &crate::AppState,
    entries: &[Entry],
    actions: &[Action],
    home: &std::path::Path,
) -> Result<Preview> {
    let mut presence = vault.presence_lookup();
    let mut result = Preview::default();
    let mut accounts = std::collections::HashSet::new();
    for (entry, action) in entries.iter().zip(actions) {
        let alias = entry.host.alias.clone();
        match action {
            Action::Conflict => {
                result.conflicts.push(alias);
                continue;
            }
            Action::New => result.new_hosts.push(alias),
            Action::Existing(idx, missing) => {
                let local = &state.hosts[*idx];
                if !local.alias.eq_ignore_ascii_case(&alias) {
                    result.duplicates.push(Duplicate {
                        incoming: alias.clone(),
                        local: local.alias.clone(),
                        account: local.credential_key(),
                        jump: local.proxy_jump.clone(),
                    });
                }
                result.matching.push(alias.clone());
                if entry.has_files() {
                    if missing.is_some() {
                        result.repairs.push(alias);
                    } else {
                        result.existing_keys.push(alias);
                    }
                }
            }
        }
        if entry.certificate.is_some() {
            result.certificates.push(entry.host.alias.clone());
        }
        if entry.identity.is_some() {
            result.keys += 1;
        }
        let key = entry.host.credential_key();
        if entry.password.is_some() && accounts.insert(key.clone()) {
            if presence(&key)? {
                result.kept_passwords += 1;
            } else {
                result.passwords += 1;
            }
        }
    }
    if let Some(extra) = &entries[0].desktop {
        result.extras(extra, home, entries)?;
    }
    Ok(result)
}

pub fn import_selected(
    store: &ConfigStore,
    encoded: &str,
    passphrase: &str,
    options: &ImportOptions,
    reviewed: &Preview,
) -> Result<String> {
    apply(
        store,
        decode(encoded, passphrase)?,
        &home_dir()?,
        options,
        Some(reviewed),
    )
}

enum Action {
    New,
    Existing(usize, Option<keys::Repair>),
    Conflict,
}

fn plan(entries: &[Entry], state: &crate::AppState, home: &std::path::Path) -> Result<Vec<Action>> {
    ensure!(!entries.is_empty(), "Empty backup");
    let aliases: HashMap<_, _> = state
        .hosts
        .iter()
        .enumerate()
        .map(|(i, h)| (h.alias.to_ascii_lowercase(), i))
        .collect();
    let mut incoming = HashMap::new();
    for (i, entry) in entries.iter().enumerate() {
        validate(&entry.host)?;
        ensure!(
            entry.password.as_deref() != Some(""),
            "Empty saved password"
        );
        ensure!(
            i == 0 || entry.desktop.is_none(),
            "Duplicate desktop settings"
        );
        if let Some(key) = &entry.identity {
            match key {
                keys::Identity::Shared(n) => ensure!(
                    *n < i && matches!(entries[*n].identity, Some(keys::Identity::Files { .. })),
                    "Invalid shared key"
                ),
                keys::Identity::Files { private, public } => {
                    keys::validate(private, public.as_deref())?
                }
            }
        }
        if let Some(cert) = &entry.certificate {
            keys::validate_certificate(cert)?;
        }
        let alias = entry.host.alias.to_ascii_lowercase();
        ensure!(
            incoming.insert(alias, i).is_none(),
            "Duplicate alias in backup: {}",
            entry.host.alias
        );
    }

    // Only compare with pre-existing profiles. A first restore must preserve
    // multiple intentional aliases in the same archive.
    let mut routes = HashMap::new();
    for (idx, host) in state.hosts.iter().enumerate() {
        routes
            .entry((
                host.hostname.as_str(),
                host.user.as_str(),
                host.port,
                host.proxy_jump.as_deref(),
            ))
            .or_insert(idx);
    }

    // Resolve gateways first, even when the backup lists them after clients.
    // Conflicting and cyclic dependencies stay blocked.
    let mut dependents = vec![Vec::new(); entries.len()];
    let mut waiting = vec![0; entries.len()];
    let mut ready = Vec::new();
    for (i, entry) in entries.iter().enumerate() {
        if let Some(jump) = &entry.host.proxy_jump {
            map_jump(jump, |alias| {
                if let Some(&parent) = incoming.get(&alias.to_ascii_lowercase()) {
                    dependents[parent].push(i);
                    waiting[i] += 1;
                }
                None
            });
        }
        if waiting[i] == 0 {
            ready.push(i);
        }
    }
    let mut actions: Vec<_> = entries.iter().map(|_| Action::Conflict).collect();
    let mut resolved = HashMap::new();
    while let Some(i) = ready.pop() {
        let entry = &entries[i];
        let host = &entry.host;
        let alias = host.alias.to_ascii_lowercase();
        let jump = host
            .proxy_jump
            .as_ref()
            .map(|j| map_jump(j, |name| resolved.get(&name.to_ascii_lowercase()).copied()));
        let idx = if let Some(&idx) = aliases.get(&alias) {
            let local = &state.hosts[idx];
            if local.hostname != host.hostname
                || local.user != host.user
                || local.port != host.port
                || (local.proxy_jump != host.proxy_jump && local.proxy_jump != jump)
            {
                continue;
            }
            Some(idx)
        } else {
            routes
                .get(&(
                    host.hostname.as_str(),
                    host.user.as_str(),
                    host.port,
                    jump.as_deref(),
                ))
                .copied()
        };
        actions[i] = if let Some(idx) = idx {
            let local = &state.hosts[idx];
            if !local.alias.eq_ignore_ascii_case(&host.alias) {
                resolved.insert(alias, local.alias.as_str());
            }
            Action::Existing(idx, keys::repair(local, entry, entries, home)?)
        } else {
            Action::New
        };
        for &child in &dependents[i] {
            waiting[child] -= 1;
            if waiting[child] == 0 {
                ready.push(child);
            }
        }
    }
    Ok(actions)
}

fn merge(store: &ConfigStore, entries: Vec<Entry>, home: &std::path::Path) -> Result<String> {
    apply(store, entries, home, &ImportOptions::default(), None)
}

fn apply_alias_choices(
    state: &mut crate::AppState,
    entries: &mut [Entry],
    actions: &mut [Action],
    options: &ImportOptions,
) -> Result<usize> {
    // Choices reference incoming aliases only. Recompute their local targets
    // under the same lock as the preview check, never trust a client index.
    let mut choices = HashMap::new();
    for (names, both) in [
        (&options.use_backup_alias, false),
        (&options.keep_both, true),
    ] {
        for name in names {
            ensure!(
                choices.insert(name.as_str(), both).is_none(),
                "Conflicting choices for {name}"
            );
        }
    }
    let mut renamed = HashMap::new();
    for (entry, action) in entries.iter().zip(actions.iter_mut()) {
        let Action::Existing(idx, _) = action else {
            continue;
        };
        let local = &state.hosts[*idx].alias;
        let name = &entry.host.alias;
        if name.eq_ignore_ascii_case(local) {
            continue;
        }
        match choices.remove(name.as_str()) {
            Some(true) => *action = Action::New,
            Some(false) => {
                ensure!(
                    !name.contains([',', '@', '=', '\\']),
                    "Invalid alias {name}"
                );
                ensure!(
                    renamed
                        .insert(local.to_ascii_lowercase(), name.clone())
                        .is_none(),
                    "Select only one replacement alias for {local}."
                );
            }
            None => {}
        }
    }
    ensure!(
        choices.is_empty(),
        "Invalid alias choice. Review the import again."
    );
    for host in &mut state.hosts {
        if let Some(name) = renamed.get(&host.alias.to_ascii_lowercase()) {
            host.alias = name.to_string();
            host.updated_at = chrono::Utc::now();
        }
        if let Some(jump) = &mut host.proxy_jump {
            let next = map_jump(jump, |name| {
                renamed.get(&name.to_ascii_lowercase()).map(String::as_str)
            });
            if next != *jump {
                *jump = next;
                host.updated_at = chrono::Utc::now();
            }
        }
    }
    let mut redirects = renamed.clone();
    for (entry, action) in entries.iter().zip(actions.iter()) {
        if let Action::Existing(idx, _) = action {
            redirects.insert(
                entry.host.alias.to_ascii_lowercase(),
                state.hosts[*idx].alias.clone(),
            );
        }
    }
    for (entry, action) in entries.iter_mut().zip(actions) {
        if let (Action::New, Some(jump)) = (action, &mut entry.host.proxy_jump) {
            *jump = map_jump(jump, |name| {
                redirects
                    .get(&name.to_ascii_lowercase())
                    .map(String::as_str)
            });
        }
    }
    Ok(renamed.len())
}

fn apply(
    store: &ConfigStore,
    mut entries: Vec<Entry>,
    home: &std::path::Path,
    options: &ImportOptions,
    reviewed: Option<&Preview>,
) -> Result<String> {
    let _lock = store.lock("config.lock")?;
    let mut state = store.load()?;
    let mut actions = plan(&entries, &state, home)?;
    let vault = PasswordVault::new(store.clone(), state.settings.vault_backend);
    if let Some(reviewed) = reviewed {
        ensure!(
            summarize(&vault, &state, &entries, &actions, home)? == *reviewed,
            "Local data changed after preview. Review the import again."
        );
    }
    let renamed = apply_alias_choices(&mut state, &mut entries, &mut actions, options)?;
    let before = state.hosts.len();
    let mut credentials = HashMap::new();
    let mut keys = keys::Restore::default();
    let mut updated = std::collections::HashSet::new();
    let mut conflicts = 0;
    let mut imported = Vec::new();
    for (i, (entry, action)) in entries.iter().zip(actions).enumerate() {
        match action {
            Action::Conflict => {
                conflicts += 1;
                continue;
            }
            Action::Existing(idx, missing) => {
                imported.push(idx);
                let host = &mut state.hosts[idx];
                if entry.has_files()
                    && !updated.contains(&idx)
                    && ((missing.is_some() && !options.skip_repairs)
                        || options.switch_keys.contains(&entry.host.alias))
                {
                    keys.restore(
                        &entries,
                        i,
                        home,
                        host,
                        missing == Some(keys::Repair::Certificate),
                    )?;
                    host.updated_at = chrono::Utc::now();
                    updated.insert(idx);
                }
            }
            Action::New => {
                let mut host = entry.host.clone();
                if entry.has_files() {
                    keys.restore(&entries, i, home, &mut host, false)?;
                }
                imported.push(state.hosts.len());
                state.hosts.push(host);
            }
        }
        if !options.skip_passwords {
            if let Some(password) = &entry.password {
                credentials.insert(entry.host.credential_key(), (password, entry.paused));
            }
        }
    }
    let updated = updated.len();
    let added = state.hosts.len() - before;
    let extras = entries[0].desktop.as_ref();
    let previous = state.settings.clone();
    if let Some(extra) = extras {
        extra.apply(options, &mut state.settings);
    }
    if added + updated > 0 || renamed > 0 || previous != state.settings {
        store.save(&state)?;
    }
    let (key_count, certificate_count) = keys.commit();
    let mut restored = 0;
    for (key, (password, paused)) in credentials {
        if vault.restore_password(&key, password, paused).context(
            "Hosts merged, but password import was incomplete. Check the vault and retry.",
        )? {
            restored += 1;
        }
    }
    let mut message = format!("Added {added} hosts, updated keys on {updated} existing hosts, restored {restored} passwords and {key_count} SSH keys. Skipped {conflicts} conflicting hosts.");
    if certificate_count > 0 {
        message += &format!(" Restored {certificate_count} SSH certificates.");
    }
    if renamed > 0 {
        message += &format!(" Renamed {renamed} hosts.");
    }
    if previous != state.settings {
        message += " Settings updated.";
    }
    if let Some(extra) = extras {
        match extra.restore_files(&entries, home, options) {
            Ok(report) => message += &report,
            Err(error) => {
                message += &format!(" File migration incomplete. Check files and retry. {error:#}")
            }
        }
    }
    let missing: Vec<_> = imported
        .iter()
        .map(|&idx| &state.hosts[idx])
        .filter(|host| {
            host.identity_file
                .iter()
                .chain(&host.certificate_file)
                .any(|raw| {
                    !raw.eq_ignore_ascii_case("none")
                        && !keys::resolve(raw, home).is_some_and(|path| path.is_file())
                })
        })
        .map(|host| host.alias.as_str())
        .collect();
    if !missing.is_empty() {
        message += &format!(
            " Check missing or unresolved IdentityFile or CertificateFile paths for {}.",
            missing.join(", ")
        );
    }
    Ok(message)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::VaultBackendMode;

    pub(super) fn setup(dir: &tempfile::TempDir) -> (ConfigStore, PasswordVault) {
        let store = ConfigStore::with_dir(dir.path());
        let mode = VaultBackendMode::EncryptedFile;
        store.update_settings(|s| s.vault_backend = mode).unwrap();
        (store.clone(), PasswordVault::new(store, mode))
    }

    #[test]
    fn system_migration_requires_verification_and_is_portable() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let (store, vault) = setup(&dir);
        let other = tempfile::tempdir()?;
        let (target, _) = setup(&other);
        let host: HostProfile = serde_json::from_value(serde_json::json!({
            "alias":"lab","user":"bob","hostname":"example.org"
        }))?;
        vault.set_password(&host.credential_key(), "saved-password")?;
        store.upsert_host(host)?;
        let options = ExportOptions {
            keepalive: true,
            ..Default::default()
        };
        assert!(
            migration_verified(&store, dir.path(), &options, |_| anyhow::bail!("cancelled"))
                .is_err()
        );
        let migration = migration_verified(&store, dir.path(), &options, |_| Ok(()))?;
        let text = std::str::from_utf8(&migration.data)?;
        assert!(
            !text.contains("saved-password") && !text.contains(migration.recovery_code.as_str())
        );
        migration.remember(&store)?;
        assert!(unlock_verified(&store, text, |_| anyhow::bail!("cancelled")).is_err());
        let code = unlock_verified(&store, text, |_| Ok(()))?.unwrap();
        assert_eq!(code, *migration.recovery_code);
        assert!(unlock_verified(&target, text, |_| panic!())?.is_none());
        assert!(unlock_verified(&store, &format!("{text}x"), |_| panic!())?.is_none());
        let entries = decode(text, &code)?;
        assert_eq!(entries[0].password.as_deref(), Some("saved-password"));
        assert!(entries[0].desktop.as_ref().unwrap().keepalive.is_some());
        Ok(())
    }

    #[test]
    fn key_export_requires_verification_and_encryption() -> Result<()> {
        let src = tempfile::tempdir()?;
        let (source, _) = setup(&src);
        let host: HostProfile = serde_json::from_value(serde_json::json!({
            "alias":"lab","user":"bob","hostname":"example.org","identity_file":"~/missing"
        }))?;
        source.upsert_host(host)?;
        let phrase = "test passphrase";
        assert!(export_keys_verified(&source, "short", src.path(), |_| panic!()).is_err());
        let denied =
            export_keys_verified(&source, phrase, src.path(), |_| anyhow::bail!("cancelled"));
        assert_eq!(denied.unwrap_err().to_string(), "cancelled");
        assert!(export_keys_verified(&source, phrase, src.path(), |_| Ok(())).is_err());
        let plain = export_verified(&source, |_| Ok(()))?;
        let mut json: serde_json::Value = serde_json::from_slice(&plain)?;
        assert!(json["entries"][0].get("identity").is_none());
        json["entries"][0]["identity"] = serde_json::json!({"Shared": 0});
        assert!(import_to(&source, &json.to_string(), "", src.path()).is_err());
        Ok(())
    }

    #[test]
    fn failed_key_restore_discards_staged_files() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let (store, _) = setup(&dir);
        let entries = serde_json::from_value(serde_json::json!([
            {"host":{"alias":"one","user":"alice","hostname":"example.org"},
             "paused":false, "identity":{"Files":{"private":"-----BEGIN OPENSSH PRIVATE KEY-----\ntest\n-----END OPENSSH PRIVATE KEY-----\n"}}},
            {"host":{"alias":"two","user":"alice","hostname":"example.net"},
             "paused":false, "identity":{"Shared":999}}
        ]))?;
        assert!(merge(&store, entries, dir.path()).is_err());
        assert!(store.load()?.hosts.is_empty());
        assert!(!dir.path().join(".ssh").exists());
        Ok(())
    }

    #[test]
    fn encrypted_key_roundtrip_preserves_shared_files_without_overwrite() -> Result<()> {
        use std::{fs, process::Command};
        let src = tempfile::tempdir()?;
        let dest = tempfile::tempdir()?;
        let (source, _) = setup(&src);
        let (target, _) = setup(&dest);
        let phrase = "test passphrase 123";
        let path = src.path().join("id_ed25519");
        let generated = Command::new("ssh-keygen")
            .args(["-q", "-t", "ed25519", "-N", "key password", "-f"])
            .arg(&path)
            .output();
        match generated {
            Ok(result) => assert!(result.status.success()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                fs::write(&path, "-----BEGIN OPENSSH PRIVATE KEY-----\ntest\n-----END OPENSSH PRIVATE KEY-----\n")?;
                fs::write(path.with_extension("pub"), "ssh-ed25519 test\n")?;
            }
            Err(e) => return Err(e.into()),
        }
        for alias in ["gateway", "other"] {
            source.upsert_host(serde_json::from_value(serde_json::json!({
                "alias":alias, "user":"alice","hostname":"example.org",
                "identity_file":"~/id_ed25519"
            }))?)?;
        }
        let (data, count) = export_keys_verified(&source, phrase, src.path(), |_| Ok(()))?;
        assert_eq!(count, 1);
        assert!(!data.contains("PRIVATE KEY"));
        assert!(import_to(&target, &data, "wrong", dest.path()).is_err());
        let ssh = dest.path().join(".ssh");
        assert!(!ssh.exists());
        fs::create_dir(&ssh)?;
        fs::write(ssh.join("id_ed25519"), "existing")?;
        import_to(&target, &data, phrase, dest.path())?;
        let hosts = target.load()?.hosts;
        assert_eq!(hosts.len(), 2);
        assert_eq!(hosts[0].identity_file, hosts[1].identity_file);
        let identity = hosts[0].identity_file.as_deref().unwrap();
        let restored = dest.path().join(identity.strip_prefix("~/").unwrap());
        assert!(fs::read(&restored)? == fs::read(&path)?);
        assert!(fs::read(restored.with_extension("pub"))? == fs::read(path.with_extension("pub"))?);
        assert_eq!(fs::read_to_string(ssh.join("id_ed25519"))?, "existing");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(fs::metadata(&restored)?.permissions().mode() & 0o777, 0o600);
            assert_eq!(
                fs::metadata(restored.parent().unwrap())?
                    .permissions()
                    .mode()
                    & 0o777,
                0o700
            );
        }
        target.sync_hosts(&ssh.join("config"))?;
        let config = fs::read_to_string(ssh.join("config"))?;
        assert_eq!(
            config.matches(&format!("IdentityFile {identity}")).count(),
            2
        );
        assert!(!config.contains("PRIVATE KEY"));
        let before = fs::read_dir(&ssh)?.count();
        import_to(&target, &data, phrase, dest.path())?;
        assert_eq!(before, fs::read_dir(&ssh)?.count());

        // A later backup still uses the old gateway name. Reuse the local key.
        let mut gateway = target.find_host_by_alias("gateway")?.unwrap();
        gateway.alias = "local-gateway".into();
        target.save_host_edit(Some("gateway"), gateway)?;
        let entries = decode(&data, phrase)?;
        let preview = preview_entries(&target, &entries, dest.path())?;
        assert_eq!(preview.duplicates[0].local, "local-gateway");
        apply(
            &target,
            entries,
            dest.path(),
            &ImportOptions::default(),
            Some(&preview),
        )?;
        assert!(target.find_host_by_alias("gateway")?.is_none());
        assert_eq!(target.load()?.hosts.len(), 2);
        assert_eq!(before, fs::read_dir(&ssh)?.count());
        Ok(())
    }

    #[test]
    fn duplicate_legacy_aliases_cannot_produce_an_unimportable_backup() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let (store, _) = setup(&dir);
        for alias in ["Lab", "LAB"] {
            store.upsert_host(serde_json::from_value(serde_json::json!({
                "alias":alias, "user":"alice", "hostname":"example.org"
            }))?)?;
        }
        let err = export_verified(&store, |_| Ok(())).unwrap_err();
        assert!(err.to_string().contains("Duplicate alias 'LAB'"));
        Ok(())
    }

    #[test]
    fn duplicate_alias_choices_preserve_credentials_and_jump_routes() -> Result<()> {
        for choice in ["local", "rename", "both"] {
            let dest = tempfile::tempdir()?;
            let (store, vault) = setup(&dest);
            let local: HostProfile = serde_json::from_value(serde_json::json!({
                "alias":"gate","hostname":"example.org","user":"user","notes":"keep"
            }))?;
            let key = local.credential_key();
            store.upsert_host(local)?;
            vault.set_password(&key, "local")?;
            store.upsert_host(serde_json::from_value(serde_json::json!({
                "alias":"old","hostname":"192.0.2.1","user":"alice","proxy_jump":"other,ssh://user@GATE:22"
            }))?)?;
            let data = serde_json::json!({"format":PLAIN_FORMAT,"entries":[
                {"host":{"alias":"new","hostname":"192.0.2.2","user":"alice","proxy_jump":"user@remote:22,other"},"paused":false},
                {"host":{"alias":"remote","hostname":"example.org","user":"user"},"password":"incoming","paused":false}
            ]}).to_string();
            let entries = decode(&data, "")?;
            let preview = preview_entries(&store, &entries, dest.path())?;
            assert_eq!(preview.new_hosts, ["new"]);
            assert_eq!(preview.matching, ["remote"]);
            assert_eq!(preview.duplicates[0].local, "gate");
            assert_eq!(preview.kept_passwords, 1);
            let mut options = ImportOptions::default();
            match choice {
                "both" => options.keep_both.push("remote".into()),
                "rename" => options.use_backup_alias.push("remote".into()),
                _ => {}
            }
            apply(&store, entries, dest.path(), &options, Some(&preview))?;
            let gateway = if choice == "rename" { "remote" } else { "gate" };
            let hop = if choice == "local" { "gate" } else { "remote" };
            assert_eq!(
                store.find_host_by_alias(gateway)?.unwrap().notes.as_deref(),
                Some("keep")
            );
            assert_eq!(
                store
                    .find_host_by_alias("new")?
                    .unwrap()
                    .proxy_jump
                    .unwrap(),
                format!("user@{hop}:22,other")
            );
            let old = store.find_host_by_alias("old")?.unwrap();
            assert_eq!(
                old.proxy_jump.unwrap(),
                if choice == "rename" {
                    "other,ssh://user@remote:22"
                } else {
                    "other,ssh://user@GATE:22"
                }
            );
            assert_eq!(vault.get_password(&key)?.as_deref(), Some("local"));
            let retry = preview_entries(&store, &decode(&data, "")?, dest.path())?;
            assert!(retry.new_hosts.is_empty() && retry.conflicts.is_empty());
            import_to(&store, &data, "", dest.path())?;
            assert_eq!(
                store.load()?.hosts.len(),
                if choice == "both" { 4 } else { 3 }
            );
        }
        Ok(())
    }

    #[test]
    fn duplicate_matching_checks_all_route_fields_and_rejects_stale_choices() -> Result<()> {
        let dest = tempfile::tempdir()?;
        let (store, _) = setup(&dest);
        let mut local: HostProfile = serde_json::from_value(serde_json::json!({
            "alias":"local","user":"alice","hostname":"127.0.0.1","port":6003,"proxy_jump":"gate"
        }))?;
        store.upsert_host(local.clone())?;
        let entries: Vec<Entry> = serde_json::from_value(serde_json::json!([
            {"host":{"alias":"copy","user":"alice","hostname":"127.0.0.1","port":6003,"proxy_jump":"gate"},"paused":false},
            {"host":{"alias":"direct","user":"alice","hostname":"127.0.0.1","port":6003},"paused":false},
            {"host":{"alias":"port","user":"alice","hostname":"127.0.0.1","port":6004,"proxy_jump":"gate"},"paused":false},
            {"host":{"alias":"user","user":"bob","hostname":"127.0.0.1","port":6003,"proxy_jump":"gate"},"paused":false},
            {"host":{"alias":"LOCAL","user":"bob","hostname":"other"},"paused":false}
        ]))?;
        let preview = preview_entries(&store, &entries, dest.path())?;
        assert_eq!(preview.new_hosts, ["direct", "port", "user"]);
        assert_eq!(preview.matching, ["copy"]);
        assert_eq!(preview.conflicts, ["LOCAL"]);
        let options = ImportOptions {
            use_backup_alias: vec!["copy".into()],
            ..Default::default()
        };
        local.alias = "changed".into();
        store.save_host_edit(Some("local"), local)?;
        assert!(apply(&store, entries, dest.path(), &options, Some(&preview)).is_err());
        assert_eq!(store.load()?.hosts.len(), 1);
        Ok(())
    }

    #[test]
    fn changed_import_plan_requires_another_preview() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let (store, _) = setup(&dir);
        let entries: Vec<Entry> = serde_json::from_value(serde_json::json!([
            {"host":{"alias":"lab","user":"alice","hostname":"example.org"},"paused":false},
            {"host":{"alias":"db","user":"alice","hostname":"db.example.org"},"paused":false}
        ]))?;
        let preview = preview_entries(&store, &entries, dir.path())?;
        store.upsert_host(entries[0].host.clone())?;
        let err = apply(
            &store,
            entries,
            dir.path(),
            &ImportOptions::default(),
            Some(&preview),
        )
        .unwrap_err();
        assert!(err.to_string().contains("changed after preview"));
        assert!(store.find_host_by_alias("db")?.is_none());
        Ok(())
    }

    #[cfg(unix)]
    #[test]
    fn preview_skips_symlinked_trust_file_without_blocking_other_files() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let ssh = dir.path().join(".ssh");
        std::fs::create_dir(&ssh)?;
        std::os::unix::fs::symlink("missing", ssh.join("known_hosts"))?;
        let extra = Extras {
            known_hosts: Some("db ssh-ed25519 key\n".into()),
            ..Default::default()
        };
        let mut preview = Preview::default();
        preview.extras(&extra, dir.path(), &[])?;
        assert_eq!((preview.known_add, preview.known_skip), (0, 1));
        Ok(())
    }

    #[test]
    fn desktop_migration_previews_repairs_and_preserves_local_data() -> Result<()> {
        use std::fs;
        let src = tempfile::tempdir()?;
        let dest = tempfile::tempdir()?;
        let (source, vault) = setup(&src);
        let (target, _) = setup(&dest);
        let ssh = src.path().join(".ssh");
        let local = dest.path().join(".ssh");
        fs::create_dir_all(ssh.join("config.d"))?;
        fs::create_dir(&local)?;
        let private =
            "-----BEGIN OPENSSH PRIVATE KEY-----\ntest\n-----END OPENSSH PRIVATE KEY-----\n";
        fs::write(ssh.join("id_ed25519"), private)?;
        fs::write(ssh.join("id_ed25519.pub"), "ssh-ed25519 public\n")?;
        fs::write(ssh.join("id_rsa"), private)?;
        fs::write(local.join("id_rsa"), "local key")?;
        fs::write(
            ssh.join("known_hosts"),
            "db ssh-ed25519 remote\nnew ssh-ed25519 key\n",
        )?;
        fs::write(local.join("known_hosts"), "db ssh-ed25519 local\n")?;
        fs::write(
            ssh.join("config"),
            "Include config.d/*.conf\nHost personal\n User me\n",
        )?;
        fs::write(ssh.join("config.d/lab.conf"), "Host lab\n User dev\n")?;
        let mut host: HostProfile = serde_json::from_value(serde_json::json!({
            "alias":"gateway","user":"alice","hostname":"example.org","identity_file":"~/.ssh/id_ed25519"
        }))?;
        source.upsert_host(host.clone())?;
        vault.set_password(&host.credential_key(), "excluded-password")?;
        source.update_settings(|s| {
            s.default_keepalive.enabled = true;
            s.theme = crate::ThemeMode::Dark;
            s.system_ssh_path = Some("/source/ssh".into());
        })?;
        source.sync_hosts(&ssh.join("config"))?;
        host.identity_file = Some("~/.ssh/missing".into());
        target.upsert_host(host)?;
        let options = ExportOptions {
            keys: true,
            defaults: true,
            known_hosts: true,
            manual: true,
            preferences: true,
            keepalive: true,
            omit_passwords: true,
        };
        let phrase = "migration test passphrase";
        let (data, count) = encrypted_verified(&source, phrase, src.path(), &options, |_| Ok(()))?;
        assert_eq!(count, 2);
        let entries = decode(&data, phrase)?;
        assert!(entries[0].password.is_none());
        let extra = entries[0].desktop.as_ref().unwrap();
        assert!(!extra.manual["config"].contains("gateway"));
        let preview = preview_entries(&target, &entries, dest.path())?;
        assert_eq!(preview.repairs, ["gateway"]);
        assert_eq!(preview.defaults, ["id_ed25519"]);
        assert_eq!(preview.kept_defaults, ["id_rsa"]);
        assert_eq!(preview.manual, ["config", "config.d/lab.conf"]);
        assert_eq!((preview.known_add, preview.known_skip), (1, 1));
        assert!(!local.join("id_ed25519").exists());
        let options = ImportOptions {
            defaults: true,
            known_hosts: true,
            manual: true,
            keepalive: true,
            preferences: true,
            ..Default::default()
        };
        let report = apply(&target, entries, dest.path(), &options, Some(&preview))?;
        assert!(!report.contains("incomplete"), "{report}");
        let state = target.load()?;
        assert_eq!(state.hosts.len(), 1);
        assert!(state.settings.default_keepalive.enabled);
        assert_eq!(state.settings.theme, crate::ThemeMode::Dark);
        assert!(state.settings.system_ssh_path.is_none());
        assert_eq!(
            state.settings.vault_backend,
            VaultBackendMode::EncryptedFile
        );
        let restored = state.hosts[0]
            .identity_file
            .as_deref()
            .unwrap()
            .strip_prefix("~/")
            .unwrap();
        assert!(fs::read_to_string(dest.path().join(restored))? == private);
        assert_eq!(fs::read_to_string(local.join("id_rsa"))?, "local key");
        assert!(fs::read_to_string(local.join("id_ed25519"))? == private);
        assert!(local.join("id_ed25519.pub").exists());
        assert_eq!(
            fs::read_to_string(local.join("known_hosts"))?,
            "db ssh-ed25519 local\nnew ssh-ed25519 key\n"
        );
        assert!(!local.join("config").exists());
        assert!(fs::read_dir(&local)?
            .flatten()
            .any(|item| item.path().join("manual/config.d/lab.conf").exists()));
        let entries = decode(&data, phrase)?;
        let preview = preview_entries(&target, &entries, dest.path())?;
        assert_eq!(preview.existing_keys, ["gateway"]);
        let new_options = ImportOptions {
            switch_keys: vec!["gateway".into()],
            ..Default::default()
        };
        apply(&target, entries, dest.path(), &new_options, Some(&preview))?;
        assert_ne!(
            target.load()?.hosts[0].identity_file,
            state.hosts[0].identity_file
        );
        assert!(dest.path().join(restored).exists());
        Ok(())
    }

    #[test]
    fn conflicting_jump_host_blocks_dependents_and_unsafe_paths_are_rejected() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let (store, _) = setup(&dir);
        store.upsert_host(serde_json::from_value(serde_json::json!({
            "alias":"gateway","user":"alice","hostname":"local"
        }))?)?;
        let entries: Vec<Entry> = serde_json::from_value(serde_json::json!([
            {"host":{"alias":"lab","user":"alice","hostname":"lab","proxy_jump":"user@GATEWAY:22"},"paused":false},
            {"host":{"alias":"gateway","user":"alice","hostname":"remote"},"paused":false}
        ]))?;
        let preview = preview_entries(&store, &entries, dir.path())?;
        assert_eq!(preview.conflicts, ["lab", "gateway"]);
        let mut extra = Extras::default();
        extra.manual.insert("../escape".into(), "test".into());
        assert!(Preview::default()
            .extras(&extra, dir.path(), &entries)
            .is_err());
        assert!(migration::default_available(dir.path(), "../escape").is_err());
        assert_eq!(
            migration::known_plan("|1|salt|hash ssh-ed25519 key\n", "foo ssh-ed25519 other\n"),
            (vec![], 1)
        );
        Ok(())
    }

    #[test]
    fn portable_backup_requires_auth_and_merges_without_overwriting() -> Result<()> {
        let src = tempfile::tempdir()?;
        let dest = tempfile::tempdir()?;
        let (source, vault) = setup(&src);
        let (target, other) = setup(&dest);
        let phrase = "test passphrase 123";
        let host: HostProfile = serde_json::from_value(serde_json::json!({
            "alias":"lab","user":"bob","hostname":"example.org","port":2200,"notes":"测试"
        }))?;
        source.upsert_host(host.clone())?;
        let key = host.credential_key();
        vault.restore_password(&key, "secret-value", true)?;
        let mut second = host.clone();
        second.alias = "server".into();
        second.user = "alice".into();
        source.upsert_host(second.clone())?;
        vault.set_password(&second.credential_key(), "remote")?;
        let mut third = host.clone();
        third.alias = "key-only".into();
        third.hostname = "example.net".into();
        source.upsert_host(third.clone())?;
        assert!(export_verified(&source, |_| anyhow::bail!("cancelled")).is_err());
        let plain = export_verified(&source, |_| Ok(()))?;
        let text = std::str::from_utf8(&plain)?;
        assert!(text.contains("secret-value"));
        assert!(import(&target, &text.replace(PLAIN_FORMAT, "unknown"), "").is_err());
        assert!(import(&target, &text[..text.len() - 1], "").is_err());
        let data = legacy_fixture(&source, phrase)?;
        assert!(!data.contains("secret-value") && !data.contains("example.org"));
        assert!(import(&target, &data, "wrong password").is_err());
        let mut damaged = data.clone();
        damaged.replace_range(60..61, if &data[60..61] == "A" { "B" } else { "A" });
        assert!(import(&target, &damaged, phrase).is_err());
        assert!(target.load()?.hosts.is_empty());
        assert!(other.get_password(&key)?.is_none());
        second.notes = Some("local".into());
        target.upsert_host(second.clone())?;
        other.set_password(&second.credential_key(), "local")?;
        import(&target, text, "")?;
        assert_eq!(other.get_password(&key)?.as_deref(), Some("secret-value"));
        import(&target, &data, phrase)?;
        assert_eq!(target.load()?.hosts.len(), 3);
        assert_eq!(
            target.find_host_by_alias("server")?.unwrap().notes,
            second.notes
        );
        assert_eq!(
            other.get_password(&second.credential_key())?.as_deref(),
            Some("local")
        );
        assert_eq!(other.get_password(&key)?.as_deref(), Some("secret-value"));
        assert!(AuthGate::paused(&target, &key)?);
        assert!(other.get_password(&third.credential_key())?.is_none());
        Ok(())
    }

    #[test]
    fn imported_alias_works_in_openssh_and_older_imports_are_repaired() -> Result<()> {
        use std::fs;
        let dir = tempfile::tempdir()?;
        let (store, _) = setup(&dir);
        let path = dir.path().join("ssh/config");
        let alias = "Super-Server-HNU";
        let data = serde_json::json!({
            "format": PLAIN_FORMAT,
            "entries": [{
                "host": {"alias": alias, "hostname": "192.0.2.17", "port": 2222, "user": "alice"},
                "password": "test-secret", "paused": false
            }]
        });
        import(&store, &data.to_string(), "")?;
        assert_eq!(store.sync_hosts(&path)?, 1);
        let config = fs::read_to_string(&path)?;
        assert!(config.contains("Host Super-Server-HNU"));
        assert!(!config.contains("test-secret"));

        // An older restore left a managed account without an OpenSSH alias.
        let manual = "Host personal\n    HostName 192.0.2.9\n";
        fs::write(&path, manual)?;
        assert_eq!(store.host_for_launch(alias, &path)?.hostname, "192.0.2.17");
        let repaired = fs::read_to_string(&path)?;
        assert!(repaired.starts_with(manual));
        assert!(repaired.contains(&config));
        store.host_for_launch(alias, &path)?;
        assert_eq!(
            fs::read_to_string(path.with_file_name("config.ssh-keeper.bak"))?,
            manual
        );
        assert_eq!(fs::read_to_string(&path)?, repaired);

        #[cfg(target_os = "linux")]
        {
            let check = std::process::Command::new("ssh")
                .args(["-G", "-F"])
                .arg(&path)
                .arg(alias)
                .output()?;
            assert!(
                check.status.success(),
                "{}",
                String::from_utf8_lossy(&check.stderr)
            );
            let effective = String::from_utf8(check.stdout)?;
            for value in ["hostname 192.0.2.17", "user alice", "port 2222"] {
                assert!(effective.lines().any(|line| line == value), "{value}");
            }
        }
        let broken = "# >>> ssh-keeper managed start >>>";
        fs::write(&path, broken)?;
        assert!(store.host_for_launch(alias, &path).is_err());
        assert_eq!(fs::read_to_string(&path)?, broken);
        Ok(())
    }

    // Run with apps/android/tests/backup.sh. Only synthetic data in temporary vaults.
    #[test]
    #[ignore = "requires Android Robolectric exchange directory"]
    fn android_exchange() -> Result<()> {
        let path = std::path::PathBuf::from(std::env::var("KEEPER_EXCHANGE")?);
        let dir = tempfile::tempdir()?;
        let (store, vault) = setup(&dir);
        let full = path.join("full.sshk");
        let code = path.join("recovery");
        let phrase = "迁移口令-测试-123456";
        let key = "bob@example.org:2222";
        if path.join("android.sshk").exists() {
            import(
                &store,
                &std::fs::read_to_string(path.join("android.sshk"))?,
                phrase,
            )?;
            assert_eq!(store.load()?.hosts.len(), 2);
            let host = store.find_host_by_alias("lab")?.unwrap();
            assert_eq!(host.proxy_jump.as_deref(), Some("relay"));
            assert_eq!(host.notes.as_deref(), Some("测试"));
            assert_eq!(host.remote_path.as_deref(), Some("/work"));
            assert_eq!(vault.get_password(key)?.as_deref(), Some("假密码🔑"));
            assert!(AuthGate::paused(&store, key)?);
            let new_dir = tempfile::tempdir()?;
            let (new_store, _) = setup(&new_dir);
            let entries = decode(
                &std::fs::read_to_string(path.join("mobile-full.sshk"))?,
                phrase,
            )?;
            apply(
                &new_store,
                entries,
                new_dir.path(),
                &ImportOptions {
                    defaults: true,
                    known_hosts: true,
                    keepalive: true,
                    preferences: true,
                    ..Default::default()
                },
                None,
            )?;
            let state = new_store.load()?;
            assert_eq!(state.hosts.len(), 2);
            assert_eq!(state.settings.default_keepalive.server_alive_interval, 35);
            assert_eq!(state.settings.theme, crate::ThemeMode::Light);
            let first = state.hosts[0].identity_file.as_deref().unwrap();
            assert_eq!(state.hosts[1].identity_file.as_deref(), Some(first));
            let restored = keys::resolve(first, new_dir.path()).unwrap();
            for host in &state.hosts {
                let name = if host.alias == "relay" {
                    "relay-cert.pub"
                } else {
                    "id_ed25519-cert.pub"
                };
                let cert = keys::resolve(host.certificate_file.as_deref().unwrap(), new_dir.path())
                    .unwrap();
                ensure!(
                    std::fs::read(cert)? == std::fs::read(path.join(".ssh").join(name))?,
                    "Wrong certificate for {}",
                    host.alias
                );
            }
            let ssh = new_dir.path().join(".ssh");
            for name in [
                "id_ed25519",
                "id_ed25519.pub",
                "id_ed25519-cert.pub",
                "id_rsa",
                "id_rsa.pub",
                "known_hosts",
            ] {
                ensure!(
                    std::fs::read(ssh.join(name))? == std::fs::read(path.join(".ssh").join(name))?,
                    "File changed in transit: {name}"
                );
            }
            ensure!(
                std::fs::read(restored)? == std::fs::read(ssh.join("id_ed25519"))?,
                "Restored key mismatch"
            );
        } else {
            for profile in [
                serde_json::json!({"alias":"relay","user":"alice","hostname":"relay.example.org"}),
                serde_json::json!({"alias":"lab","user":"bob","hostname":"example.org","port":2222,
                    "proxy_jump":"relay","notes":"测试","remote_path":"/work"}),
            ] {
                store.upsert_host(serde_json::from_value(profile)?)?;
            }
            vault.restore_password(key, "假密码🔑", true)?;
            std::fs::write(
                path.join("desktop.sshk.json"),
                &*export_verified(&store, |_| Ok(()))?,
            )?;
            std::fs::write(path.join("desktop.sshk"), legacy_fixture(&store, phrase)?)?;
            let ssh = path.join(".ssh");
            std::fs::create_dir_all(&ssh)?;
            for (kind, pass) in [("ed25519", ""), ("rsa", "test-only")] {
                ensure!(
                    std::process::Command::new("ssh-keygen")
                        .args(["-q", "-t", kind, "-N", pass, "-C", "synthetic", "-f"])
                        .arg(ssh.join(format!("id_{kind}")))
                        .status()?
                        .success(),
                    "Test key generation failed"
                );
            }
            // Same private key, distinct user certificates for gateway and target.
            ensure!(std::process::Command::new("ssh-keygen")
                .current_dir(&ssh)
                .args(["-q", "-t", "ed25519", "-N", "", "-f", "test_ca"])
                .status()?
                .success());
            for principal in ["alice", "bob"] {
                ensure!(std::process::Command::new("ssh-keygen")
                    .current_dir(&ssh)
                    .args([
                        "-q",
                        "-s",
                        "test_ca",
                        "-I",
                        principal,
                        "-n",
                        principal,
                        "id_ed25519.pub"
                    ])
                    .status()?
                    .success());
                if principal == "alice" {
                    std::fs::rename(ssh.join("id_ed25519-cert.pub"), ssh.join("relay-cert.pub"))?;
                }
            }
            let public = std::fs::read_to_string(ssh.join("id_ed25519.pub"))?;
            std::fs::write(
                ssh.join("known_hosts"),
                format!(
                    "relay.example.org {}\n",
                    public
                        .split_whitespace()
                        .take(2)
                        .collect::<Vec<_>>()
                        .join(" ")
                ),
            )?;
            for mut host in store.load()?.hosts {
                host.identity_file = Some("~/.ssh/id_ed25519".to_string());
                if host.alias == "relay" {
                    host.certificate_file = Some("~/.ssh/relay-cert.pub".to_string());
                }
                store.upsert_host(host)?;
            }
            store.update_settings(|s| {
                s.default_keepalive.enabled = true;
                s.default_keepalive.server_alive_interval = 35;
                s.theme = crate::ThemeMode::Light;
            })?;
            let migration = migration_verified(
                &store,
                &path,
                &ExportOptions {
                    keys: true,
                    defaults: true,
                    known_hosts: true,
                    keepalive: true,
                    preferences: true,
                    ..Default::default()
                },
                |_| Ok(()),
            )?;
            std::fs::write(full, migration.data.as_slice())?;
            std::fs::write(code, migration.recovery_code.as_bytes())?;
        }
        Ok(())
    }
}
