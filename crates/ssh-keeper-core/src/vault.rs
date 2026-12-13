use std::collections::BTreeMap;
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

impl PasswordVault {
    pub fn new(store: ConfigStore, mode: VaultBackendMode) -> Self {
        Self { store, mode }
    }

    pub fn set_password(&self, key: &str, password: &str) -> Result<ActiveVaultBackend> {
        match self.mode {
            VaultBackendMode::Keyring => {
                self.keyring_set(key, password)?;
                Ok(ActiveVaultBackend::Keyring)
            }
            VaultBackendMode::EncryptedFile => {
                self.file_set(key, password)?;
                Ok(ActiveVaultBackend::EncryptedFile)
            }
            VaultBackendMode::Auto => {
                if self.keyring_set(key, password).is_ok() {
                    // Verify read-back because some headless Linux keyring daemons fail lazily.
                    if self.keyring_get(key).ok().flatten().as_deref() == Some(password) {
                        return Ok(ActiveVaultBackend::Keyring);
                    }
                }
                self.file_set(key, password)?;
                Ok(ActiveVaultBackend::EncryptedFile)
            }
        }
    }

    pub fn get_password(&self, key: &str) -> Result<Option<String>> {
        match self.mode {
            VaultBackendMode::Keyring => self.keyring_get(key),
            VaultBackendMode::EncryptedFile => self.file_get(key),
            VaultBackendMode::Auto => {
                if let Ok(Some(pw)) = self.keyring_get(key) {
                    return Ok(Some(pw));
                }
                self.file_get(key)
            }
        }
    }

    pub fn delete_password(&self, key: &str) -> Result<()> {
        match self.mode {
            VaultBackendMode::Keyring => self.keyring_delete(key),
            VaultBackendMode::EncryptedFile => self.file_delete(key),
            VaultBackendMode::Auto => {
                let _ = self.keyring_delete(key);
                let _ = self.file_delete(key);
                Ok(())
            }
        }
    }

    pub fn has_password(&self, key: &str) -> bool {
        self.get_password(key).ok().flatten().is_some()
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
        if key_path.exists() {
            let raw = fs::read_to_string(&key_path)
                .with_context(|| format!("failed to read {}", key_path.display()))?;
            let bytes = B64
                .decode(raw.trim())
                .context("failed to decode vault key")?;
            let digest = Sha256::digest(&bytes);
            let mut key = [0u8; 32];
            key.copy_from_slice(&digest);
            return Ok(key);
        }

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
        if !vault_path.exists() {
            return Ok(BTreeMap::new());
        }
        let key = self.load_or_create_file_key()?;
        let cipher = Aes256Gcm::new_from_slice(&key)
            .map_err(|e| anyhow!("cipher init error: {e}"))?;

        let raw = fs::read_to_string(&vault_path)
            .with_context(|| format!("failed to read {}", vault_path.display()))?;
        let payload: EncryptedVaultPayload = serde_json::from_str(&raw)
            .with_context(|| format!("failed to parse {}", vault_path.display()))?;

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
        let cipher = Aes256Gcm::new_from_slice(&key)
            .map_err(|e| anyhow!("cipher init error: {e}"))?;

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
