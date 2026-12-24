use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::Path;

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};
use anyhow::{anyhow, Context, Result};
use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::auth::AuthGate;
use crate::model::VaultBackendMode;
use crate::store::ConfigStore;

const KEYRING_SERVICE: &str = "io.ssh-keeper.passwords";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ActiveVaultBackend {
    Keyring,
    EncryptedFile,
}

#[derive(Debug, Serialize, Deserialize)]
struct EncryptedVaultPayload {
    version: u8,
    nonce_b64: String,
    ciphertext_b64: String,
}

/// Cross-platform password vault with OS Keyring support and AES-256-GCM encrypted file fallback.
#[derive(Debug, Clone)]
pub struct PasswordVault {
    store: ConfigStore,
    mode: VaultBackendMode,
}

enum WriteMode {
    Manual,
    Insert { paused: bool },
    FirstLogin,
    Confirmed(u64),
}

impl PasswordVault {
    pub(crate) fn replace_paused(&self, key: &str, password: &str, revision: u64) -> Result<()> {
        self.write_password(key, password, WriteMode::Confirmed(revision))?;
        Ok(())
    }

    pub fn new(store: ConfigStore, mode: VaultBackendMode) -> Self {
        Self { store, mode }
    }

    pub fn set_password(&self, key: &str, password: &str) -> Result<ActiveVaultBackend> {
        self.write_password(key, password, WriteMode::Manual)?
            .context("Password was not saved")
    }

    pub(crate) fn insert_password(&self, key: &str, password: &str) -> Result<bool> {
        Ok(self
            .write_password(key, password, WriteMode::FirstLogin)?
            .is_some())
    }

    pub(crate) fn restore_password(&self, key: &str, password: &str, paused: bool) -> Result<bool> {
        Ok(self
            .write_password(key, password, WriteMode::Insert { paused })?
            .is_some())
    }

    fn write_password(
        &self,
        key: &str,
        password: &str,
        mode: WriteMode,
    ) -> Result<Option<ActiveVaultBackend>> {
        anyhow::ensure!(!password.is_empty(), "Password cannot be empty");
        let mut gate = AuthGate::acquire(&self.store, key)?;
        let _lock = self.store.lock("vault.lock")?;
        match mode {
            WriteMode::FirstLogin | WriteMode::Insert { .. }
                if gate.is_paused() || self.get_password(key)?.is_some() =>
            {
                return Ok(None)
            }
            WriteMode::Confirmed(revision) => {
                anyhow::ensure!(
                    gate.is_paused()
                        && gate.revision() == revision
                        && self.get_password(key)?.is_some(),
                    "Saved credential changed during login. Update skipped."
                );
            }
            _ => {}
        }
        let backend: Result<ActiveVaultBackend> = match self.mode {
            VaultBackendMode::Keyring => {
                self.keyring_set(key, password)?;
                Ok(ActiveVaultBackend::Keyring)
            }
            VaultBackendMode::EncryptedFile => {
                self.file_set(key, password)?;
                Ok(ActiveVaultBackend::EncryptedFile)
            }
            VaultBackendMode::Auto => {
                match self.keyring_get(key) {
                    Ok(Some(_)) => {
                        // Never silently shadow a previously readable OS credential.
                        self.keyring_set(key, password)?;
                        Ok(ActiveVaultBackend::Keyring)
                    }
                    Ok(None)
                        if !self.load_file_map()?.contains_key(key)
                            && self.keyring_set(key, password).is_ok()
                            && self.keyring_get(key)?.as_deref() == Some(password) =>
                    {
                        Ok(ActiveVaultBackend::Keyring)
                    }
                    Err(err) if !self.load_file_map()?.contains_key(key) => return Err(err),
                    _ => {
                        self.file_set(key, password)?;
                        Ok(ActiveVaultBackend::EncryptedFile)
                    }
                }
            }
        };
        let backend = backend?;
        let verified =
            matches!(mode, WriteMode::FirstLogin | WriteMode::Confirmed(_)).then_some(self.mode);
        gate.changed(matches!(mode, WriteMode::Insert { paused: true }), verified)?;
        Ok(Some(backend))
    }

    pub fn get_password(&self, key: &str) -> Result<Option<String>> {
        match self.mode {
            VaultBackendMode::Keyring => self.keyring_get(key),
            VaultBackendMode::EncryptedFile => self.file_get(key),
            VaultBackendMode::Auto => match self.keyring_get(key) {
                Ok(Some(pw)) => Ok(Some(pw)),
                Ok(None) => self.file_get(key),
                Err(err) => self.file_get(key)?.map(Some).ok_or(err),
            },
        }
    }

    pub fn delete_password(&self, key: &str) -> Result<()> {
        let mut gate = AuthGate::acquire(&self.store, key)?;
        let _lock = self.store.lock("vault.lock")?;
        match self.mode {
            VaultBackendMode::Keyring => self.keyring_delete(key)?,
            VaultBackendMode::EncryptedFile => self.file_delete(key)?,
            VaultBackendMode::Auto => {
                // Check readability before deleting either copy.
                let has_file = self.load_file_map()?.contains_key(key);
                if self.keyring_get(key)?.is_some() {
                    self.keyring_delete(key)?;
                }
                if has_file {
                    self.file_delete(key)?;
                }
            }
        }
        gate.changed(false, None)
    }

    /// Keep only key names for the lifetime of one dashboard refresh.
    pub fn presence_lookup(&self) -> impl FnMut(&str) -> Result<bool> + '_ {
        let mut file_keys = None;
        let mut checked = BTreeMap::new();
        move |key| {
            if let Some(&present) = checked.get(key) {
                return Ok(present);
            }
            let os = match self.mode {
                VaultBackendMode::EncryptedFile => Ok(None),
                _ => self.keyring_get(key),
            };
            let present = if self.mode == VaultBackendMode::Keyring || matches!(os, Ok(Some(_))) {
                os?.is_some()
            } else {
                let keys = file_keys.get_or_insert_with(|| {
                    self.load_file_map()
                        .map(|map| map.into_keys().collect::<BTreeSet<_>>())
                });
                if keys.as_ref().map_err(|e| anyhow!("{e}"))?.contains(key) {
                    true
                } else {
                    os?.is_some()
                }
            };
            checked.insert(key.to_owned(), present);
            Ok(present)
        }
    }

    fn keyring_entry(key: &str) -> Result<keyring::Entry> {
        keyring::Entry::new(KEYRING_SERVICE, key).map_err(|e| anyhow!("keyring error: {e}"))
    }

    fn keyring_set(&self, key: &str, password: &str) -> Result<()> {
        let entry = Self::keyring_entry(key)?;
        entry
            .set_password(password)
            .map_err(|e| anyhow!("keyring set_password failed: {e}"))
    }

    fn keyring_get(&self, key: &str) -> Result<Option<String>> {
        let entry = Self::keyring_entry(key)?;
        match entry.get_password() {
            Ok(pw) => Ok(Some(pw)),
            Err(keyring::Error::NoEntry) => Ok(None),
            Err(e) => Err(anyhow!("keyring get_password failed: {e}")),
        }
    }

    fn keyring_delete(&self, key: &str) -> Result<()> {
        let entry = Self::keyring_entry(key)?;
        match entry.delete_credential() {
            Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
            Err(e) => Err(anyhow!("keyring delete_credential failed: {e}")),
        }
    }

    fn load_or_create_file_key(&self) -> Result<[u8; 32]> {
        self.store.ensure_dir()?;
        let key_path = self.store.vault_key_path();
        if key_path.try_exists()? {
            let raw = fs::read_to_string(&key_path)
                .with_context(|| format!("failed to read {}", key_path.display()))?;
            let bytes = B64
                .decode(raw.trim())
                .context("failed to decode vault key")?;
            anyhow::ensure!(bytes.len() == 32, "Invalid vault key length");
            let digest = Sha256::digest(&bytes);
            let mut key = [0u8; 32];
            key.copy_from_slice(&digest);
            return Ok(key);
        }

        anyhow::ensure!(
            !self.store.vault_file_path().try_exists()?,
            "Missing vault.key. Restore the original key to unlock vault.enc"
        );
        let mut random_material = [0u8; 32];
        rand::thread_rng().fill_bytes(&mut random_material);
        let encoded = B64.encode(random_material);
        write_restricted_file(&key_path, encoded.as_bytes())?;

        let digest = Sha256::digest(random_material);
        let mut key = [0u8; 32];
        key.copy_from_slice(&digest);
        Ok(key)
    }

    fn load_file_map(&self) -> Result<BTreeMap<String, String>> {
        let vault_path = self.store.vault_file_path();
        if !vault_path.try_exists()? {
            return Ok(BTreeMap::new());
        }
        let key = self.load_or_create_file_key()?;
        let cipher =
            Aes256Gcm::new_from_slice(&key).map_err(|e| anyhow!("cipher init error: {e}"))?;

        let raw = fs::read_to_string(&vault_path)
            .with_context(|| format!("failed to read {}", vault_path.display()))?;
        let payload: EncryptedVaultPayload = serde_json::from_str(&raw)
            .with_context(|| format!("failed to parse {}", vault_path.display()))?;

        anyhow::ensure!(payload.version == 1, "Unsupported vault format");
        let nonce_bytes = B64
            .decode(&payload.nonce_b64)
            .context("invalid vault nonce")?;
        if nonce_bytes.len() != 12 {
            return Err(anyhow!("invalid vault nonce length"));
        }
        let ciphertext = B64
            .decode(&payload.ciphertext_b64)
            .context("invalid vault ciphertext")?;

        let plaintext = cipher
            .decrypt(Nonce::from_slice(&nonce_bytes), ciphertext.as_ref())
            .map_err(|_| anyhow!("failed to decrypt vault.enc (key mismatch or corrupted file)"))?;
        let map: BTreeMap<String, String> =
            serde_json::from_slice(&plaintext).context("corrupted vault JSON payload")?;
        Ok(map)
    }

    fn save_file_map(&self, map: &BTreeMap<String, String>) -> Result<()> {
        self.store.ensure_dir()?;
        let key = self.load_or_create_file_key()?;
        let cipher =
            Aes256Gcm::new_from_slice(&key).map_err(|e| anyhow!("cipher init error: {e}"))?;

        let plaintext = serde_json::to_vec(map)?;
        let mut nonce_bytes = [0u8; 12];
        rand::thread_rng().fill_bytes(&mut nonce_bytes);
        let ciphertext = cipher
            .encrypt(Nonce::from_slice(&nonce_bytes), plaintext.as_ref())
            .map_err(|e| anyhow!("vault encryption failed: {e}"))?;

        let payload = EncryptedVaultPayload {
            version: 1,
            nonce_b64: B64.encode(nonce_bytes),
            ciphertext_b64: B64.encode(ciphertext),
        };
        let serialized = serde_json::to_string_pretty(&payload)?;
        let vault_path = self.store.vault_file_path();
        write_restricted_file(&vault_path, serialized.as_bytes())
    }

    fn file_set(&self, key: &str, password: &str) -> Result<()> {
        let mut map = self.load_file_map()?;
        map.insert(key.to_string(), password.to_string());
        self.save_file_map(&map)
    }

    fn file_get(&self, key: &str) -> Result<Option<String>> {
        let map = self.load_file_map()?;
        Ok(map.get(key).cloned())
    }

    fn file_delete(&self, key: &str) -> Result<()> {
        let mut map = self.load_file_map()?;
        if map.remove(key).is_some() {
            self.save_file_map(&map)?;
        }
        Ok(())
    }
}

fn write_restricted_file(path: &Path, content: &[u8]) -> Result<()> {
    let tmp = path.with_extension("tmp");
    fs::write(&tmp, content).with_context(|| format!("failed to write {}", tmp.display()))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600))?;
    }
    fs::rename(&tmp, path).with_context(|| format!("failed to replace {}", path.display()))?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    #[test]
    fn presence_lookup_reads_once_and_refreshes_on_next_dashboard() {
        let dir = TempDir::new().unwrap();
        let vault = PasswordVault::new(
            ConfigStore::with_dir(dir.path()),
            VaultBackendMode::EncryptedFile,
        );
        vault.set_password("a", "one").unwrap();
        vault.set_password("b", "two").unwrap();
        let mut lookup = vault.presence_lookup();
        assert!(lookup("a").unwrap());
        vault.delete_password("b").unwrap();
        assert!(lookup("b").unwrap());
        assert!(!lookup("missing").unwrap());
        assert!(!vault.presence_lookup()("b").unwrap());
    }

    #[test]
    fn missing_key_does_not_replace_ciphertext_or_report_empty() {
        let dir = TempDir::new().unwrap();
        let store = ConfigStore::with_dir(dir.path());
        let vault = PasswordVault::new(store.clone(), VaultBackendMode::EncryptedFile);
        vault.set_password("a", "one").unwrap();
        let bytes = fs::read(store.vault_file_path()).unwrap();
        fs::remove_file(store.vault_key_path()).unwrap();
        assert!(vault.presence_lookup()("a").is_err());
        assert!(vault.set_password("a", "two").is_err());
        assert!(vault.delete_password("a").is_err());
        assert!(!store.vault_key_path().exists());
        assert_eq!(fs::read(store.vault_file_path()).unwrap(), bytes);
    }

    #[test]
    fn encrypted_file_vault_roundtrip() {
        let dir = TempDir::new().unwrap();
        let store = ConfigStore::with_dir(dir.path());
        let vault = PasswordVault::new(store, VaultBackendMode::EncryptedFile);

        assert_eq!(vault.get_password("alice@10.0.0.1:22").unwrap(), None);

        let backend = vault
            .set_password("alice@10.0.0.1:22", "s3cr3t!@#")
            .unwrap();
        assert_eq!(backend, ActiveVaultBackend::EncryptedFile);
        assert_eq!(
            vault.get_password("alice@10.0.0.1:22").unwrap().as_deref(),
            Some("s3cr3t!@#")
        );

        // Ensure ciphertext on disk does not contain plaintext password
        let on_disk = fs::read_to_string(dir.path().join("vault.enc")).unwrap();
        assert!(!on_disk.contains("s3cr3t!@#"));

        vault.delete_password("alice@10.0.0.1:22").unwrap();
        assert_eq!(vault.get_password("alice@10.0.0.1:22").unwrap(), None);
    }
}
