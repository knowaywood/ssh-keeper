#[cfg(feature = "desktop")]
pub mod backup;
#[cfg(feature = "desktop")]
pub mod auth;
pub mod launcher;
pub mod model;
#[cfg(feature = "desktop")]
pub mod os_auth;
#[cfg(all(feature = "desktop", any(windows, test)))]
pub mod proxy;
pub mod ssh_args;
pub mod ssh_config;
#[cfg(feature = "desktop")]
pub mod store;
#[cfg(feature = "desktop")]
pub mod vault;
#[cfg(feature = "desktop")]
pub mod vscode;

pub use launcher::ConnectionTestResult;
pub use model::{
    AppSettings, AppState, CredentialStatus, HostProfile, HostView, KeepaliveConfig, ThemeMode,
    VaultBackendMode,
};
#[cfg(feature = "desktop")]
pub use os_auth::verify_os_user;
#[cfg(feature = "desktop")]
pub use store::ConfigStore;
#[cfg(feature = "desktop")]
pub use vault::{ActiveVaultBackend, PasswordVault};
