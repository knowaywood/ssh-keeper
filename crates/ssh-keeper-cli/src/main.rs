use std::env;
use std::fs;
use std::path::PathBuf;

use anyhow::{anyhow, Context, Result};
use chrono::Utc;
use clap::{Parser, Subcommand};
use ssh_keeper_core::ssh_config::{
    default_ssh_config_path, parse_ssh_config_hosts, sync_ssh_config,
};
use ssh_keeper_core::vscode::{
    bind_vscode_ssh, default_vscode_settings_path, get_vscode_ssh_path, unbind_vscode_ssh,
};
use ssh_keeper_core::{verify_os_user, ConfigStore, HostProfile, KeepaliveConfig, PasswordVault};

#[derive(Parser)]
#[command(
    name = "ssh-keeper",
    version,
    about = "Cross-platform SSH password manager & keepalive helper for VS Code Remote-SSH"
)]
struct Cli {
    #[command(subcommand)]
    command: Commands,
}

#[derive(Subcommand)]
enum Commands {
    /// Manage SSH host profiles
    Host {
        #[command(subcommand)]
        action: HostCommands,
    },
    /// Configure default SSH keepalive parameters
    Keepalive {
        /// Enable or disable global keepalive
        #[arg(long, default_value_t = true)]
        enabled: bool,
        /// Seconds between keepalive packets (ServerAliveInterval)
        #[arg(long, default_value_t = 60)]
        interval: u32,
        /// Missed keepalives before disconnect (ServerAliveCountMax)
        #[arg(long, default_value_t = 3)]
        count_max: u32,
        /// Enable TCPKeepAlive
        #[arg(long, default_value_t = true)]
        tcp: bool,
    },
    /// Sync managed hosts & keepalive rules to ~/.ssh/config
    Sync {
        /// Optional custom path to ssh config file
        #[arg(long)]
        ssh_config: Option<PathBuf>,
    },
    /// Import existing host entries from ~/.ssh/config
    Import {
        /// Optional custom path to ssh config file
        #[arg(long)]
        ssh_config: Option<PathBuf>,
    },
    /// Bind or unbind VS Code Remote-SSH (`remote.SSH.path`)
    Vscode {
        #[command(subcommand)]
        action: VscodeCommands,
    },
    /// Show overall ssh-keeper status
    Status,
}

#[derive(Subcommand)]
enum HostCommands {
    /// Add or update an SSH host profile and store its password
    Add {
        /// Short alias used in VS Code and ~/.ssh/config
        alias: String,
        /// Hostname or IP address
        #[arg(long)]
        host: String,
        /// SSH username
        #[arg(long)]
        user: String,
        /// SSH port
        #[arg(long, default_value_t = 22)]
        port: u16,
        /// Password (omit to enter securely via interactive prompt)
        #[arg(long)]
        password: Option<String>,
        /// Skip storing a password (e.g. key-only host)
        #[arg(long, default_value_t = false)]
        no_password: bool,
        /// Optional private key path
        #[arg(long)]
        identity_file: Option<String>,
        /// Optional OpenSSH user certificate path
        #[arg(long)]
        certificate_file: Option<String>,
        /// Optional ProxyJump host
        #[arg(long)]
        proxy_jump: Option<String>,
        /// Optional default remote folder for VS Code
        #[arg(long)]
        remote_path: Option<String>,
        /// Optional per-host ServerAliveInterval override
        #[arg(long)]
        interval: Option<u32>,
        /// Optional per-host ServerAliveCountMax override
        #[arg(long)]
        count_max: Option<u32>,
        /// Do not auto-sync ~/.ssh/config after saving
        #[arg(long, default_value_t = false)]
        no_sync: bool,
    },
    /// List all managed hosts
    List,
    /// Update the stored password for an existing host
    Passwd {
        /// Host alias
        alias: String,
        /// Password (omit to enter interactively)
        #[arg(long)]
        password: Option<String>,
    },
    /// View the stored password after verifying your OS login account
    ShowPassword {
        /// Host alias
        alias: String,
    },
    /// Remove a host profile and its stored password
    Remove {
        /// Host alias
        alias: String,
        /// Do not auto-sync ~/.ssh/config after removal
        #[arg(long, default_value_t = false)]
        no_sync: bool,
    },
}

#[derive(Subcommand)]
enum VscodeCommands {
    /// Point VS Code `remote.SSH.path` to ssh-keeper-wrap
    Bind {
        /// Optional custom path to VS Code settings.json
        #[arg(long)]
        settings: Option<PathBuf>,
        /// Optional explicit path to ssh-keeper-wrap binary
        #[arg(long)]
        wrapper: Option<PathBuf>,
    },
    /// Restore VS Code `remote.SSH.path` to its previous value
    Unbind {
        /// Optional custom path to VS Code settings.json
        #[arg(long)]
        settings: Option<PathBuf>,
    },
    /// Show current VS Code Remote-SSH binding status
    Status {
        /// Optional custom path to VS Code settings.json
        #[arg(long)]
        settings: Option<PathBuf>,
    },
}

fn main() -> Result<()> {
    let cli = Cli::parse();
    let store = ConfigStore::default_store()?;

    match cli.command {
        Commands::Host { action } => handle_host(&store, action),
        Commands::Keepalive {
            enabled,
            interval,
            count_max,
            tcp,
        } => {
            let updated = store.update_settings(|s| {
                s.default_keepalive = KeepaliveConfig {
                    enabled,
                    server_alive_interval: interval,
                    server_alive_count_max: count_max,
                    tcp_keep_alive: tcp,
                };
            })?;
            println!(
                "Updated default keepalive: enabled={}, ServerAliveInterval={}, ServerAliveCountMax={}, TCPKeepAlive={}",
                updated.default_keepalive.enabled,
                updated.default_keepalive.server_alive_interval,
                updated.default_keepalive.server_alive_count_max,
                if updated.default_keepalive.tcp_keep_alive { "yes" } else { "no" }
            );
            Ok(())
        }
        Commands::Sync { ssh_config } => {
            let state = store.load()?;
            let path = match ssh_config {
                Some(p) => p,
                None => default_ssh_config_path()?,
            };
            sync_ssh_config(&path, &state.hosts, &state.settings.default_keepalive)?;
            println!(
                "Synced {} host(s) to {}",
                state.hosts.len(),
                path.display()
            );
            Ok(())
        }
        Commands::Import { ssh_config } => {
            let path = match ssh_config {
                Some(p) => p,
                None => default_ssh_config_path()?,
            };
            if !path.exists() {
                return Err(anyhow!("SSH config file not found: {}", path.display()));
            }
            let content = fs::read_to_string(&path)?;
            let hosts = parse_ssh_config_hosts(&content);
            let mut count = 0usize;
            for h in hosts {
                if store.find_host_by_alias(&h.alias)?.is_none() {
                    store.upsert_host(h)?;
                    count += 1;
                }
            }
            println!("Imported {} new host(s) from {}.", count, path.display());
            Ok(())
        }
        Commands::Vscode { action } => handle_vscode(&store, action),
        Commands::Status => handle_status(&store),
    }
}

fn handle_host(store: &ConfigStore, action: HostCommands) -> Result<()> {
    let state = store.load()?;
    let vault = PasswordVault::new(store.clone(), state.settings.vault_backend);

    match action {
        HostCommands::Add {
            alias,
            host,
            user,
            port,
            password,
            no_password,
            identity_file,
            certificate_file,
            proxy_jump,
            remote_path,
            interval,
            count_max,
            no_sync,
        } => {
            let keepalive = if interval.is_some() || count_max.is_some() {
                let def = &state.settings.default_keepalive;
                Some(KeepaliveConfig {
                    enabled: true,
                    server_alive_interval: interval.unwrap_or(def.server_alive_interval),
                    server_alive_count_max: count_max.unwrap_or(def.server_alive_count_max),
                    tcp_keep_alive: def.tcp_keep_alive,
                })
            } else {
                None
            };

            let profile = HostProfile {
                alias: alias.clone(),
                hostname: host,
                port,
                user,
                identity_file,
                certificate_file,
                proxy_jump,
                remote_path,
                notes: None,
                keepalive,
                created_at: Utc::now(),
                updated_at: Utc::now(),
            };

            let cred_key = profile.credential_key();
            let saved = store.upsert_host(profile)?;

            if !no_password {
                let pw = match password {
                    Some(p) => Some(p),
                    None => {
                        eprint!("Enter SSH password for {cred_key} (leave empty to skip): ");
                        let input = rpassword::read_password()?;
                        if input.is_empty() {
                            None
                        } else {
                            Some(input)
                        }
                    }
                };
                if let Some(pw) = pw {
                    let backend = vault.set_password(&cred_key, &pw)?;
                    println!("Password saved securely (backend: {backend:?}).");
                }
            }

            if !no_sync {
                if let Ok(cfg_path) = default_ssh_config_path() {
                    let latest = store.load()?;
                    sync_ssh_config(&cfg_path, &latest.hosts, &latest.settings.default_keepalive)?;
                    println!("Synced to {}", cfg_path.display());
                }
            }

            println!("Saved host: {} ({})", saved.alias, saved.credential_key());
            Ok(())
        }
        HostCommands::List => {
            if state.hosts.is_empty() {
                println!("No managed hosts yet. Run `ssh-keeper host add` to create one.");
                return Ok(());
            }
            println!(
                "{:<18} {:<28} {:<10} {:<12}",
                "ALIAS", "TARGET", "PASSWORD", "KEEPALIVE"
            );
            let mut lookup = vault.presence_lookup();
            for h in &state.hosts {
                let key = h.credential_key();
                let has_pw = match lookup(&key) {
                    Err(_) => "vault error",
                    Ok(false) => "none",
                    Ok(true) => match ssh_keeper_core::auth::AuthGate::saved_status(
                        store, &key, state.settings.vault_backend,
                    )? {
                        ssh_keeper_core::CredentialStatus::Paused => "paused",
                        ssh_keeper_core::CredentialStatus::Verified => "verified",
                        _ => "saved",
                    },
                };
                let ka = h.effective_keepalive(&state.settings.default_keepalive);
                let ka_str = if ka.enabled {
                    format!("{}s x {}", ka.server_alive_interval, ka.server_alive_count_max)
                } else {
                    "off".to_string()
                };
                println!(
                    "{:<18} {:<28} {:<10} {}",
                    h.alias, key, has_pw, ka_str
                );
            }
            Ok(())
        }
        HostCommands::Passwd { alias, password } => {
            let host = store
                .find_host_by_alias(&alias)?
                .ok_or_else(|| anyhow!("Host alias not found: {alias}"))?;
            let key = host.credential_key();
            let pw = match password {
                Some(p) => p,
                None => {
                    eprint!("Enter new password for {key}: ");
                    rpassword::read_password()?
                }
            };
            let backend = vault.set_password(&key, &pw)?;
            println!("Updated password for {} (backend: {backend:?}).", host.alias);
            Ok(())
        }
        HostCommands::ShowPassword { alias } => {
            let host = store
                .find_host_by_alias(&alias)?
                .ok_or_else(|| anyhow!("Host alias not found: {alias}"))?;
            let key = host.credential_key();
            verify_os_user(&format!(
                "Verify your system account to view the password for {alias} ({key})"
            ))?;
            let pw = vault
                .get_password(&key)?
                .ok_or_else(|| anyhow!("Password entry not found"))?;
            println!("{pw}");
            Ok(())
        }
        HostCommands::Remove { alias, no_sync } => {
            let removed = store
                .remove_host(&alias)?
                .ok_or_else(|| anyhow!("Host alias not found: {alias}"))?;
            if !no_sync {
                if let Ok(cfg_path) = default_ssh_config_path() {
                    let latest = store.load()?;
                    sync_ssh_config(&cfg_path, &latest.hosts, &latest.settings.default_keepalive)?;
                }
            }
            println!("Removed host (shared credentials retained): {}", removed.alias);
            Ok(())
        }
    }
}

fn handle_vscode(store: &ConfigStore, action: VscodeCommands) -> Result<()> {
    match action {
        VscodeCommands::Bind { settings, wrapper } => {
            let settings_path = match settings {
                Some(p) => p,
                None => default_vscode_settings_path()?,
            };
            let wrapper_path = match wrapper {
                Some(p) => p,
                None => default_wrapper_binary_path()?,
            };
            if !wrapper_path.exists() {
                return Err(anyhow!(
                    "SSH proxy executable not found: {}",
                    wrapper_path.display()
                ));
            }
            let prev = bind_vscode_ssh(&settings_path, &wrapper_path)?;
            // Only overwrite saved previous path if it wasn't already our wrapper.
            if prev.as_deref() != wrapper_path.to_str() {
                store.update_settings(|s| {
                    s.previous_vscode_ssh_path = prev;
                })?;
            }
            println!(
                "Bound VS Code Remote-SSH:\n  settings.json: {}\n  remote.SSH.path -> {}",
                settings_path.display(),
                wrapper_path.display()
            );
            Ok(())
        }
        VscodeCommands::Unbind { settings } => {
            let settings_path = match settings {
                Some(p) => p,
                None => default_vscode_settings_path()?,
            };
            let state = store.load()?;
            unbind_vscode_ssh(
                &settings_path,
                state.settings.previous_vscode_ssh_path.as_deref(),
            )?;
            println!("Restored VS Code Remote-SSH settings: {}", settings_path.display());
            Ok(())
        }
        VscodeCommands::Status { settings } => {
            let settings_path = match settings {
                Some(p) => p,
                None => default_vscode_settings_path()?,
            };
            let current = get_vscode_ssh_path(&settings_path)?;
            println!("VS Code settings.json: {}", settings_path.display());
            println!(
                "remote.SSH.path: {}",
                current.as_deref().unwrap_or("(unset, using system default ssh)")
            );
            Ok(())
        }
    }
}

fn handle_status(store: &ConfigStore) -> Result<()> {
    let state = store.load()?;
    let ka = &state.settings.default_keepalive;
    println!("Config directory: {}", store.config_dir().display());
    println!("Managed hosts: {}", state.hosts.len());
    println!(
        "Default keepalive: {} (ServerAliveInterval={}s, ServerAliveCountMax={}, TCPKeepAlive={})",
        if ka.enabled { "enabled" } else { "disabled" },
        ka.server_alive_interval,
        ka.server_alive_count_max,
        if ka.tcp_keep_alive { "yes" } else { "no" }
    );
    println!("Vault backend: {:?}", state.settings.vault_backend);
    if let Ok(wrapper) = default_wrapper_binary_path() {
        println!(
            "Proxy binary: {} ({})",
            wrapper.display(),
            if wrapper.exists() { "ready" } else { "missing" }
        );
    }
    if let Ok(settings_path) = default_vscode_settings_path() {
        let bound = get_vscode_ssh_path(&settings_path).ok().flatten();
        println!(
            "VS Code remote.SSH.path: {}",
            bound.as_deref().unwrap_or("(not bound)")
        );
    }
    Ok(())
}

fn default_wrapper_binary_path() -> Result<PathBuf> {
    let exe = env::current_exe().context("cannot determine current executable path")?;
    let dir = exe
        .parent()
        .ok_or_else(|| anyhow!("cannot determine executable directory"))?;
    let name = if cfg!(windows) {
        "ssh-keeper-wrap.exe"
    } else {
        "ssh-keeper-wrap"
    };
    Ok(dir.join(name))
}
