//! Portable backups contain managed hosts and their credentials only.
use crate::{auth::AuthGate, verify_os_user, ConfigStore, HostProfile, PasswordVault};
use aes_gcm::{aead::Aead, Aes256Gcm, KeyInit, Nonce};
use anyhow::{anyhow, ensure, Context, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use ring::pbkdf2;
use serde::{Deserialize, Serialize};
use std::{collections::HashMap, num::NonZeroU32};
use zeroize::{Zeroize, Zeroizing};

const PREFIX: &str = "SSH-KEEPER-1:";
const LIMIT: usize = 16 * 1024 * 1024;

#[derive(Serialize, Deserialize)]
struct Entry {
    host: HostProfile,
    password: Option<String>,
    paused: bool,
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

pub fn export(store: &ConfigStore) -> Result<Zeroizing<Vec<u8>>> {
    export_verified(store, verify_os_user)
}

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

fn read_entries(store: &ConfigStore) -> Result<Vec<Entry>> {
    let _lock = store.lock("config.lock")?;
    let state = store.load()?;
    ensure!(!state.hosts.is_empty(), "No hosts to export");
    let vault = PasswordVault::new(store.clone(), state.settings.vault_backend);
    let mut entries = Vec::new();
    for host in state.hosts {
        validate(&host)?;
        let key = host.credential_key();
        let gate = AuthGate::acquire(store, &key)?;
        entries.push(Entry {
            host,
            password: vault
                .get_password(&key)
                .context("Cannot read all saved passwords. Check the vault before exporting.")?,
            paused: gate.is_paused(),
        });
    }
    Ok(entries)
}

// Generate legacy fixtures for the encrypted Android and desktop import tests.
#[cfg(test)]
fn legacy_fixture(store: &ConfigStore, passphrase: &str) -> Result<String> {
    let bytes = Zeroizing::new(serde_json::to_vec(&read_entries(store)?)?);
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
    let token = |s: &str| {
        !s.is_empty()
            && !s.starts_with('-')
            && !s
                .chars()
                .any(|c| c.is_whitespace() || c.is_control() || "*?!#\"'\x60$;&|<>".contains(c))
    };
    ensure!(
        host.port != 0
            && token(&host.alias)
            && token(&host.hostname)
            && token(&host.user)
            && host.proxy_jump.as_deref().is_none_or(token)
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
    ensure!(encoded.len() <= LIMIT, "Backup exceeds 16 MiB");
    let entries = if encoded.starts_with(PREFIX) {
        decrypt_legacy(encoded, passphrase)?
    } else {
        let backup: PlainBackup =
            serde_json::from_str(encoded).map_err(|_| anyhow!("Invalid SSH Keeper backup"))?;
        ensure!(
            backup.format == PLAIN_FORMAT,
            "Unsupported SSH Keeper backup"
        );
        backup.entries
    };
    merge(store, entries)
}

fn decrypt_legacy(encoded: &str, passphrase: &str) -> Result<Vec<Entry>> {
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

fn merge(store: &ConfigStore, entries: Vec<Entry>) -> Result<String> {
    ensure!(!entries.is_empty(), "Empty backup");
    for entry in &entries {
        validate(&entry.host)?;
        ensure!(
            entry.password.as_deref() != Some(""),
            "Empty saved password"
        );
    }
    let _lock = store.lock("config.lock")?;
    let mut state = store.load()?;
    let vault = PasswordVault::new(store.clone(), state.settings.vault_backend);
    let before = state.hosts.len();
    let mut aliases: HashMap<_, _> = state
        .hosts
        .iter()
        .map(|h| (h.alias.to_ascii_lowercase(), h.credential_key()))
        .collect();
    let mut credentials = HashMap::new();
    for entry in &entries {
        let alias = entry.host.alias.to_ascii_lowercase();
        let key = entry.host.credential_key();
        if let Some(existing) = aliases.get(&alias) {
            if existing != &key {
                continue;
            }
        } else {
            aliases.insert(alias, key.clone());
            state.hosts.push(entry.host.clone());
        }
        if let Some(password) = &entry.password {
            credentials.insert(key, (password, entry.paused));
        }
    }
    let added = state.hosts.len() - before;
    if added > 0 {
        store.save(&state)?;
    }
    let mut restored = 0;
    for (key, (password, paused)) in credentials {
        if vault.restore_password(&key, password, paused).context(
            "Hosts merged, but password import was incomplete. Check the vault and retry.",
        )? {
            restored += 1;
        }
    }
    Ok(format!(
        "Added {added} hosts and {restored} passwords. Skipped {} existing aliases.",
        entries.len() - added
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::VaultBackendMode;

    fn setup(dir: &tempfile::TempDir) -> (ConfigStore, PasswordVault) {
        let store = ConfigStore::with_dir(dir.path());
        let mode = VaultBackendMode::EncryptedFile;
        store.update_settings(|s| s.vault_backend = mode).unwrap();
        (store.clone(), PasswordVault::new(store, mode))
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
        }
        Ok(())
    }
}
