#[cfg(feature = "desktop")]
use std::fs;
#[cfg(feature = "desktop")]
use std::io::Write;
#[cfg(feature = "desktop")]
use std::path::{Path, PathBuf};

#[cfg(feature = "desktop")]
use anyhow::{Context, Result};
use chrono::Utc;
#[cfg(feature = "desktop")]
use directories::BaseDirs;

use crate::model::{HostProfile, KeepaliveConfig};

pub(crate) const BLOCK_START: &str = "# >>> ssh-keeper managed start >>>";
pub(crate) const BLOCK_END: &str = "# <<< ssh-keeper managed end <<<";

#[cfg(feature = "desktop")]
pub(crate) fn valid_config_token(s: &str) -> bool {
    !s.is_empty()
        && !s.starts_with('-')
        && !s
            .chars()
            .any(|c| c.is_whitespace() || c.is_control() || "*?!#\"'\x60$;&|<>".contains(c))
}

#[cfg(feature = "desktop")]
/// Returns the default `~/.ssh/config` path.
pub fn default_ssh_config_path() -> Result<PathBuf> {
    let base = BaseDirs::new().context("unable to determine home directory")?;
    Ok(base.home_dir().join(".ssh").join("config"))
}

/// Render the managed SSH config block for the given hosts and default keepalive.
pub fn render_managed_block(hosts: &[HostProfile], defaults: &KeepaliveConfig) -> String {
    let mut lines = Vec::new();
    lines.push(BLOCK_START.to_string());
    lines.push("# Managed automatically by ssh-keeper. Manual edits inside this block will be overwritten.".to_string());

    for host in hosts {
        let ka = host.effective_keepalive(defaults);
        lines.push(String::new());
        lines.push(format!("Host {}", host.alias));
        lines.push(format!("    HostName {}", host.hostname));
        lines.push(format!("    User {}", host.user));
        lines.push(format!("    Port {}", host.port));
        for (directive, path) in [
            ("IdentityFile", &host.identity_file),
            ("CertificateFile", &host.certificate_file),
        ] {
            if let Some(key) = path.as_deref().filter(|p| !p.trim().is_empty()) {
                let key = unquote(key.trim());
                if key.contains(char::is_whitespace) || key.contains('#') {
                    lines.push(format!(r#"    {directive} "{key}""#));
                } else {
                    lines.push(format!("    {directive} {key}"));
                }
            }
        }
        if let Some(ref jump) = host.proxy_jump {
            if !jump.trim().is_empty() {
                lines.push(format!("    ProxyJump {}", jump.trim()));
            }
        }
        if ka.enabled {
            lines.push(format!(
                "    ServerAliveInterval {}",
                ka.server_alive_interval
            ));
            lines.push(format!(
                "    ServerAliveCountMax {}",
                ka.server_alive_count_max
            ));
            lines.push(format!(
                "    TCPKeepAlive {}",
                if ka.tcp_keep_alive { "yes" } else { "no" }
            ));
        }
    }

    lines.push(String::new());
    lines.push(BLOCK_END.to_string());
    lines.join("\n")
}

#[cfg(feature = "desktop")]
/// Safely replace or append the ssh-keeper managed block inside `~/.ssh/config`
/// without altering any user-authored configuration outside the markers.
pub fn sync_ssh_config(
    config_path: &Path,
    hosts: &[HostProfile],
    defaults: &KeepaliveConfig,
) -> Result<()> {
    for host in hosts {
        if let Some(path) = &host.certificate_file {
            anyhow::ensure!(
                valid_certificate_path(path),
                "Invalid CertificateFile for {}",
                host.alias
            );
        }
    }
    if let Some(parent) = config_path.parent() {
        if !parent.exists() {
            fs::create_dir_all(parent)?;
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = fs::set_permissions(parent, fs::Permissions::from_mode(0o700));
            }
        }
    }

    // Resolve a user-managed symlink without replacing the link itself.
    let path = if config_path.is_symlink() {
        fs::canonicalize(config_path).context("Cannot resolve SSH config symlink")?
    } else {
        config_path.to_path_buf()
    };
    let parent = path.parent().context("Invalid SSH config path")?;
    let lock = fs::File::options()
        .create(true)
        .truncate(false)
        .read(true)
        .write(true)
        .open(parent.join(".ssh-keeper-sync.lock"))?;
    lock.lock()?;
    let exists = path.try_exists()?;
    let existing = if exists {
        fs::read_to_string(&path).with_context(|| format!("failed to read {}", path.display()))?
    } else {
        String::new()
    };
    let start = existing.find(BLOCK_START);
    let end = existing.find(BLOCK_END);
    anyhow::ensure!(
        (start.is_none() && end.is_none())
            || (start < end
                && start.is_some()
                && start == existing.rfind(BLOCK_START)
                && end == existing.rfind(BLOCK_END)),
        "SSH Keeper markers are incomplete or duplicated. Check the SSH config before syncing."
    );
    let block = render_managed_block(hosts, defaults);
    let updated = replace_or_append_block(&existing, &block);
    if updated == existing {
        return Ok(());
    }
    let replace = |dest: &Path, content: &str| -> Result<()> {
        let mut tmp = tempfile::NamedTempFile::new_in(parent)?;
        tmp.write_all(content.as_bytes())?;
        tmp.as_file().sync_all()?;
        tmp.persist(dest)
            .with_context(|| format!("failed to replace {}", dest.display()))?;
        Ok(())
    };
    if exists {
        let mut backup = path.as_os_str().to_owned();
        backup.push(".ssh-keeper.bak");
        replace(Path::new(&backup), &existing)?;
        anyhow::ensure!(
            fs::read_to_string(&path)? == existing,
            "SSH config was edited during sync. Please retry."
        );
    }
    replace(&path, &updated)
}

#[cfg(feature = "desktop")]
fn replace_or_append_block(existing: &str, new_block: &str) -> String {
    if let (Some(start), Some(end)) = (existing.find(BLOCK_START), existing.find(BLOCK_END)) {
        if start < end {
            let after_end = end + BLOCK_END.len();
            let prefix = existing[..start].trim_end_matches('\n');
            let suffix = existing[after_end..].trim_start_matches('\n');

            let mut out = String::new();
            if !prefix.is_empty() {
                out.push_str(prefix);
                out.push_str("\n\n");
            }
            out.push_str(new_block);
            out.push('\n');
            if !suffix.is_empty() {
                out.push('\n');
                out.push_str(suffix);
                if !out.ends_with('\n') {
                    out.push('\n');
                }
            }
            return out;
        }
    }

    let trimmed = existing.trim_end();
    if trimmed.is_empty() {
        format!("{new_block}\n")
    } else {
        format!("{trimmed}\n\n{new_block}\n")
    }
}

#[cfg(feature = "desktop")]
pub(crate) fn valid_certificate_path(path: &str) -> bool {
    !path.trim().is_empty() && !path.contains('"') && !path.chars().any(char::is_control)
}

/// Parse existing host entries from an `~/.ssh/config` file for import.
/// Ignores wildcard patterns like `Host *` or `Host *.example.com`.
pub fn parse_ssh_config_hosts(content: &str) -> Vec<HostProfile> {
    let mut results = Vec::new();
    let mut current_aliases: Vec<String> = Vec::new();
    let mut hostname: Option<String> = None;
    let mut user: Option<String> = None;
    let mut port: u16 = 22;
    let mut identity_file: Option<String> = None;
    let mut certificate_file: Option<String> = None;
    let mut proxy_jump: Option<String> = None;
    let mut alive_interval: Option<u32> = None;
    let mut alive_count: Option<u32> = None;
    let mut tcp_keep_alive: Option<bool> = None;

    let mut supplemental = Vec::new();
    let mut flush = |aliases: &mut Vec<String>,
                     hostname: &mut Option<String>,
                     user: &mut Option<String>,
                     port: &mut u16,
                     identity_file: &mut Option<String>,
                     certificate_file: &mut Option<String>,
                     proxy_jump: &mut Option<String>,
                     alive_interval: &mut Option<u32>,
                     alive_count: &mut Option<u32>,
                     tcp_keep_alive: &mut Option<bool>,
                     out: &mut Vec<HostProfile>| {
        if !aliases.is_empty() {
            // Keep separate CertificateFile-only sections until we know which
            // aliases already have a connection profile, in either file order.
            let cert_only = certificate_file.is_some()
                && hostname.is_none()
                && user.is_none()
                && *port == 22
                && identity_file.is_none()
                && proxy_jump.is_none();
            let profiles = if cert_only { &mut supplemental } else { out };
            let now = Utc::now();
            for alias in aliases.drain(..) {
                if alias.contains('*') || alias.contains('?') || alias.starts_with('!') {
                    continue;
                }
                let hn = hostname.clone().unwrap_or_else(|| alias.clone());
                let usr = user.clone().unwrap_or_else(|| "root".to_string());
                let keepalive = if alive_interval.is_some()
                    || alive_count.is_some()
                    || tcp_keep_alive.is_some()
                {
                    let def = KeepaliveConfig::default();
                    Some(KeepaliveConfig {
                        enabled: true,
                        server_alive_interval: alive_interval.unwrap_or(def.server_alive_interval),
                        server_alive_count_max: alive_count.unwrap_or(def.server_alive_count_max),
                        tcp_keep_alive: tcp_keep_alive.unwrap_or(def.tcp_keep_alive),
                    })
                } else {
                    None
                };
                profiles.push(HostProfile {
                    alias,
                    hostname: hn,
                    port: *port,
                    user: usr,
                    identity_file: identity_file.clone(),
                    certificate_file: certificate_file.clone(),
                    proxy_jump: proxy_jump.clone(),
                    remote_path: None,
                    notes: None,
                    keepalive,
                    created_at: now,
                    updated_at: now,
                });
            }
        }
        *hostname = None;
        *user = None;
        *port = 22;
        *identity_file = None;
        *certificate_file = None;
        *proxy_jump = None;
        *alive_interval = None;
        *alive_count = None;
        *tcp_keep_alive = None;
    };

    for raw_line in content.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let (key, val) = match split_key_value(line) {
            Some(pair) => pair,
            None => continue,
        };
        match key.to_ascii_lowercase().as_str() {
            "host" | "match" => {
                flush(
                    &mut current_aliases,
                    &mut hostname,
                    &mut user,
                    &mut port,
                    &mut identity_file,
                    &mut certificate_file,
                    &mut proxy_jump,
                    &mut alive_interval,
                    &mut alive_count,
                    &mut tcp_keep_alive,
                    &mut results,
                );
                if key.eq_ignore_ascii_case("host") {
                    current_aliases = val
                        .split_whitespace()
                        .map(unquote)
                        .filter(|alias| !alias.is_empty() && !alias.contains('"'))
                        .map(str::to_owned)
                        .collect();
                }
            }
            "hostname" => hostname = Some(val.to_string()),
            "user" => user = Some(val.to_string()),
            "port" => {
                if let Ok(p) = val.parse::<u16>() {
                    port = p;
                }
            }
            "identityfile" => identity_file = Some(val.to_string()),
            "certificatefile" if certificate_file.is_none() => {
                certificate_file = Some(val.to_string())
            }
            "proxyjump" => proxy_jump = Some(val.to_string()),
            "serveraliveinterval" => alive_interval = val.parse().ok(),
            "serveralivecountmax" => alive_count = val.parse().ok(),
            "tcpkeepalive" => {
                tcp_keep_alive = Some(val.eq_ignore_ascii_case("yes") || val == "1");
            }
            _ => {}
        }
    }

    flush(
        &mut current_aliases,
        &mut hostname,
        &mut user,
        &mut port,
        &mut identity_file,
        &mut certificate_file,
        &mut proxy_jump,
        &mut alive_interval,
        &mut alive_count,
        &mut tcp_keep_alive,
        &mut results,
    );

    if !supplemental.is_empty() {
        let mut indices = std::collections::HashMap::new();
        for (i, host) in results.iter().enumerate() {
            indices.entry(host.alias.to_ascii_lowercase()).or_insert(i);
        }
        for host in supplemental {
            let name = host.alias.to_ascii_lowercase();
            if let Some(&i) = indices.get(&name) {
                if results[i].certificate_file.is_none() {
                    results[i].certificate_file = host.certificate_file;
                }
            } else {
                indices.insert(name, results.len());
                results.push(host);
            }
        }
    }
    results
}

fn unquote(value: &str) -> &str {
    value
        .strip_prefix('"')
        .and_then(|v| v.strip_suffix('"'))
        .unwrap_or(value)
}

fn split_key_value(line: &str) -> Option<(&str, &str)> {
    let sep = line.find(|c: char| c == '=' || c.is_whitespace())?;
    let key = &line[..sep];
    let rest = line[sep..].trim_start();
    let mut value = rest.strip_prefix('=').unwrap_or(rest).trim_start();
    let mut quoted = false;
    let mut escaped = false;
    let mut token_start = true;
    for (i, c) in value.char_indices() {
        if escaped {
            escaped = false;
        } else if c == '\\' {
            escaped = true;
        } else if c == '"' {
            quoted = !quoted;
        } else if c == '#' && !quoted && token_start {
            value = value[..i].trim_end();
            break;
        }
        token_start = c.is_whitespace();
    }
    if !key.eq_ignore_ascii_case("host") {
        value = unquote(value);
    }
    (!key.is_empty() && !value.is_empty()).then_some((key, value))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(feature = "desktop")]
    use tempfile::TempDir;

    #[cfg(feature = "desktop")]
    #[test]
    fn sync_backs_up_and_preserves_a_damaged_config() {
        let dir = TempDir::new().unwrap();
        let path = dir.path().join("config");
        let orig = "Host example\n    User test\n";
        fs::write(&path, orig).unwrap();
        sync_ssh_config(&path, &[], &KeepaliveConfig::default()).unwrap();
        let backup = dir.path().join("config.ssh-keeper.bak");
        assert_eq!(fs::read_to_string(&backup).unwrap(), orig);
        fs::write(&path, BLOCK_START).unwrap();
        assert!(sync_ssh_config(&path, &[], &KeepaliveConfig::default()).is_err());
        assert_eq!(fs::read_to_string(&path).unwrap(), BLOCK_START);
        assert_eq!(fs::read_to_string(backup).unwrap(), orig);
    }

    #[cfg(feature = "desktop")]
    #[test]
    fn sync_preserves_user_entries_and_updates_block() {
        let dir = TempDir::new().unwrap();
        let path = dir.path().join("config");
        fs::write(&path, "Host manual\n    HostName 1.2.3.4\n    User bob\n").unwrap();

        let host = HostProfile {
            alias: "gpu-box".into(),
            hostname: "10.0.0.8".into(),
            port: 2222,
            user: "gilgamesh".into(),
            identity_file: None,
            certificate_file: None,
            proxy_jump: None,
            remote_path: None,
            notes: None,
            keepalive: None,
            created_at: Utc::now(),
            updated_at: Utc::now(),
        };

        let enabled_ka = KeepaliveConfig {
            enabled: true,
            ..KeepaliveConfig::default()
        };
        sync_ssh_config(&path, std::slice::from_ref(&host), &enabled_ka).unwrap();
        let content1 = fs::read_to_string(&path).unwrap();
        assert!(content1.contains("Host manual"));
        assert!(content1.contains("Host gpu-box"));
        assert!(content1.contains("ServerAliveInterval 60"));

        // Re-sync with keepalive disabled should omit ServerAliveInterval
        let mut host2 = host;
        host2.port = 2200;
        sync_ssh_config(&path, &[host2], &KeepaliveConfig::default()).unwrap();
        let content2 = fs::read_to_string(&path).unwrap();
        assert_eq!(content2.matches(BLOCK_START).count(), 1);
        assert!(content2.contains("Port 2200"));
        assert!(!content2.contains("Port 2222"));
        assert!(!content2.contains("ServerAliveInterval"));
        assert!(content2.contains("Host manual"));
    }

    #[test]
    fn comments_match_and_quoted_key_paths_round_trip() {
        let hosts = parse_ssh_config_hosts(
            r#"
Host "一号机" lab # two names
    HostName = server.example # primary
    User alice # account
    IdentityFile "~/.ssh/a # b=key" # comment
Match user root
    User wrong
    Port 2022
Host last
    Port=2200 # alternate
"#,
        );
        assert_eq!(hosts.len(), 3);
        assert_eq!(hosts[0].alias, "一号机");
        assert_eq!(hosts[1].alias, "lab");
        assert_eq!(hosts[0].hostname, "server.example");
        assert_eq!(hosts[0].user, "alice");
        assert_eq!(hosts[0].port, 22);
        assert_eq!(hosts[2].port, 2200);
        let config = render_managed_block(&hosts, &KeepaliveConfig::default());
        assert!(config.contains(r#"IdentityFile "~/.ssh/a # b=key""#));
        assert_eq!(
            parse_ssh_config_hosts(&config)[0].identity_file.as_deref(),
            Some("~/.ssh/a # b=key")
        );
    }

    #[test]
    fn parse_existing_hosts_ignores_wildcards() {
        let sample = r#"
Host *
    ServerAliveInterval 30

Host dev-server
    HostName 192.168.1.50
    User alice
    Port 2202
    ServerAliveInterval 45
"#;
        let parsed = parse_ssh_config_hosts(sample);
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0].alias, "dev-server");
        assert_eq!(parsed[0].hostname, "192.168.1.50");
        assert_eq!(parsed[0].user, "alice");
        assert_eq!(parsed[0].port, 2202);
        assert_eq!(
            parsed[0].keepalive.as_ref().unwrap().server_alive_interval,
            45
        );
    }
}
