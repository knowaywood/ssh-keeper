use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

/// SSH keepalive settings applied to connections.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct KeepaliveConfig {
    /// Whether SSH keepalive is enabled (requires user to turn on).
    #[serde(default)]
    pub enabled: bool,
    /// Seconds between keepalive packets (`ServerAliveInterval`).
    pub server_alive_interval: u32,
    /// Number of missed keepalives before disconnecting (`ServerAliveCountMax`).
    pub server_alive_count_max: u32,
    /// Enable OS-level TCP keepalive (`TCPKeepAlive`).
    pub tcp_keep_alive: bool,
}

impl Default for KeepaliveConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            server_alive_interval: 60,
            server_alive_count_max: 3,
            tcp_keep_alive: true,
        }
    }
}

/// A managed SSH host profile.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct HostProfile {
    /// Short alias used in `~/.ssh/config` and VS Code (e.g. `prod-gpu`).
    pub alias: String,
    /// Hostname or IP address (`HostName`).
    pub hostname: String,
    /// SSH port (default 22).
    #[serde(default = "default_port")]
    pub port: u16,
    /// SSH login username (`User`).
    pub user: String,
    /// Optional path to private key (`IdentityFile`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub identity_file: Option<String>,
    /// OpenSSH user certificate associated with this identity.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub certificate_file: Option<String>,
    /// Optional jump host (`ProxyJump`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub proxy_jump: Option<String>,
    /// Optional default remote folder when opening in VS Code.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub remote_path: Option<String>,
    /// Optional notes/description.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub notes: Option<String>,
    /// Optional per-host keepalive override; falls back to global settings if `None`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub keepalive: Option<KeepaliveConfig>,
    /// Timestamp when created.
    #[serde(default = "Utc::now")]
    pub created_at: DateTime<Utc>,
    /// Timestamp when last updated.
    #[serde(default = "Utc::now")]
    pub updated_at: DateTime<Utc>,
}

fn default_port() -> u16 {
    22
}

impl HostProfile {
    /// Canonical credential key used in the password vault: `user@hostname:port`.
    pub fn credential_key(&self) -> String {
        format!("{}@{}:{}", self.user, self.hostname, self.port)
    }

    /// Resolve effective keepalive config using global defaults when no override is set.
    pub fn effective_keepalive<'a>(&'a self, defaults: &'a KeepaliveConfig) -> &'a KeepaliveConfig {
        self.keepalive.as_ref().unwrap_or(defaults)
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum VaultBackendMode {
    /// Try OS keyring first; fall back to local AES-256-GCM encrypted file if unavailable.
    #[default]
    Auto,
    /// Strictly use OS keyring (Windows Credential Manager / macOS Keychain / Linux Secret Service).
    Keyring,
    /// Always use local AES-256-GCM encrypted vault file.
    EncryptedFile,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum ThemeMode {
    /// Follow the operating system appearance preference.
    #[default]
    System,
    /// Light appearance.
    Light,
    /// Dark appearance.
    Dark,
}

/// Global application settings shared by CLI, wrapper, and desktop GUI.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AppSettings {
    /// Default keepalive applied to all hosts (and ad-hoc SSH connections via wrapper).
    #[serde(default)]
    pub default_keepalive: KeepaliveConfig,
    /// Whether to automatically accept unknown host keys (`yes`) on first connect.
    #[serde(default)]
    pub auto_accept_host_key: bool,
    /// Record first-use passwords after a matching OpenSSH authentication.
    #[serde(default = "default_record")]
    pub auto_record_passwords: bool,
    /// Preferred password storage backend.
    #[serde(default)]
    pub vault_backend: VaultBackendMode,
    /// Release the desktop window on minimize or close, leaving the tray running.
    #[serde(default = "default_tray_mode")]
    pub tray_mode: bool,
    /// Desktop UI theme mode (`system`, `light`, or `dark`).
    #[serde(default)]
    pub theme: ThemeMode,
    /// Original VS Code `remote.SSH.path` saved before binding, so it can be restored cleanly.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub previous_vscode_ssh_path: Option<String>,
    /// Optional explicit path to the real system `ssh` binary.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub system_ssh_path: Option<String>,
    /// Whether initial auto-import from `~/.ssh/config` has already run once.
    #[serde(default)]
    pub initial_ssh_config_imported: bool,
}

fn default_tray_mode() -> bool {
    cfg!(windows)
}

fn default_record() -> bool {
    true
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            default_keepalive: KeepaliveConfig::default(),
            auto_accept_host_key: false,
            auto_record_passwords: true,
            vault_backend: VaultBackendMode::Auto,
            tray_mode: default_tray_mode(),
            theme: ThemeMode::System,
            previous_vscode_ssh_path: None,
            system_ssh_path: None,
            initial_ssh_config_imported: false,
        }
    }
}

/// Root persisted state stored in `config.json`.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct AppState {
    #[serde(default)]
    pub settings: AppSettings,
    #[serde(default)]
    pub hosts: Vec<HostProfile>,
}

#[derive(Debug, Clone, Copy, Serialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum CredentialStatus {
    Saved,
    Verified,
    Paused,
    Missing,
    VaultError,
    StatusError,
}

impl CredentialStatus {
    pub fn from_saved(saved: bool, paused: impl FnOnce() -> Option<bool>) -> Self {
        if !saved {
            return Self::Missing;
        }
        match paused() {
            Some(true) => Self::Paused,
            Some(false) => Self::Saved,
            None => Self::StatusError,
        }
    }
}

/// Public dashboard data. Secret storage and user verification stay with each platform.
#[derive(Debug, Clone, Serialize)]
pub struct HostView {
    pub profile: HostProfile,
    pub has_password: bool,
    pub credential_status: CredentialStatus,
    pub credential_key: String,
    pub effective_keepalive: KeepaliveConfig,
}

impl HostView {
    pub fn new(profile: HostProfile, status: CredentialStatus, defaults: &KeepaliveConfig) -> Self {
        Self {
            credential_key: profile.credential_key(),
            effective_keepalive: profile.effective_keepalive(defaults).clone(),
            has_password: !matches!(
                status,
                CredentialStatus::Missing | CredentialStatus::VaultError
            ),
            credential_status: status,
            profile,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn same_endpoint_has_separate_accounts_and_status() {
        let defaults = KeepaliveConfig::default();
        let view = |user: &str, saved, paused| {
            let profile = serde_json::from_value(serde_json::json!({
                "alias": "lab", "user": user, "hostname": "192.0.2.1"
            }))
            .unwrap();
            HostView::new(
                profile,
                CredentialStatus::from_saved(saved, || paused),
                &defaults,
            )
        };
        let a = view("alice", true, Some(true));
        let b = view("bob", false, None);
        assert_eq!(a.credential_key, "alice@192.0.2.1:22");
        assert_eq!(b.credential_key, "bob@192.0.2.1:22");
        assert_eq!(a.credential_status, CredentialStatus::Paused);
        assert!(a.has_password);
        assert_eq!(b.credential_status, CredentialStatus::Missing);
        assert!(!b.has_password);
        assert_eq!(a.effective_keepalive, defaults);
        assert_eq!(
            view("bob", true, None).credential_status,
            CredentialStatus::StatusError
        );
    }
}
