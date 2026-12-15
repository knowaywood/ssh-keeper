use crate::model::KeepaliveConfig;

/// Options in OpenSSH `ssh(1)` that take a following argument.
const OPTS_WITH_ARG: &[char] = &[
    'B', 'b', 'c', 'D', 'E', 'e', 'F', 'I', 'i', 'J', 'L', 'l', 'm', 'O', 'o', 'P', 'p', 'Q', 'R',
    'S', 'W', 'w',
];

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedSshArgs {
    /// True for informational/control invocations (`-V`, `-G`, `-Q`, `-O`) that should
    /// be forwarded directly to system `ssh` without modification.
    pub passthrough_only: bool,
    /// Raw destination token (e.g. `my-server`, `alice@10.0.0.1`, `ssh://alice@10.0.0.1:2222`).
    pub destination: Option<String>,
    /// Index in `args` where `destination` appears (for inserting `-o` options before it).
    pub destination_index: Option<usize>,
    /// Extracted host or alias.
    pub host: Option<String>,
    /// Extracted username (from `-l` or `user@host`).
    pub user: Option<String>,
    /// Extracted port (from `-p` or `ssh://...:port`).
    pub port: Option<u16>,
    pub proxy_jump: Option<String>,
    /// Whether caller already passed `ServerAliveInterval`.
    pub has_server_alive_interval: bool,
    /// Whether caller already passed `ServerAliveCountMax`.
    pub has_server_alive_count_max: bool,
    /// Whether caller already passed `TCPKeepAlive`.
    pub has_tcp_keep_alive: bool,
}

/// Parse an OpenSSH command-line argument slice (excluding argv[0]).
pub fn parse_ssh_args(args: &[String]) -> ParsedSshArgs {
    let mut parsed = ParsedSshArgs {
        passthrough_only: false,
        destination: None,
        destination_index: None,
        host: None,
        user: None,
        port: None,
        proxy_jump: None,
        has_server_alive_interval: false,
        has_server_alive_count_max: false,
        has_tcp_keep_alive: false,
    };

    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if arg == "--" {
            if i + 1 < args.len() {
                set_destination(&mut parsed, &args[i + 1], i + 1);
            }
            break;
        }

        if arg.starts_with('-') && arg.len() > 1 {
            let mut chars = arg[1..].chars().peekable();
            while let Some(flag) = chars.next() {
                if matches!(flag, 'V' | 'G' | 'Q' | 'O') {
                    parsed.passthrough_only = true;
                }
                if OPTS_WITH_ARG.contains(&flag) {
                    let rest: String = chars.collect();
                    let opt_val = if !rest.is_empty() {
                        Some(rest)
                    } else if i + 1 < args.len() {
                        i += 1;
                        Some(args[i].clone())
                    } else {
                        None
                    };

                    if let Some(val) = opt_val {
                        match flag {
                            'J' => parsed.proxy_jump = Some(val),
                            'l' => parsed.user = Some(val),
                            'p' => {
                                if let Ok(p) = val.parse::<u16>() {
                                    parsed.port = Some(p);
                                }
                            }
                            'o' => inspect_o_option(&mut parsed, &val),
                            _ => {}
                        }
                    }
                    break;
                }
            }
            i += 1;
            continue;
        }

        // First non-option token is the destination; everything after is the remote command.
        set_destination(&mut parsed, arg, i);
        break;
    }

    parsed
}

fn inspect_o_option(parsed: &mut ParsedSshArgs, val: &str) {
    let (key, value) = val.trim().split_once(['=', ' ', '\t']).unwrap_or((val, ""));
    let value = value.trim().trim_start_matches('=').trim();
    match key.to_ascii_lowercase().as_str() {
        "user" if parsed.user.is_none() => parsed.user = Some(value.into()),
        "port" if parsed.port.is_none() => parsed.port = value.parse().ok(),
        "proxyjump" if parsed.proxy_jump.is_none() => parsed.proxy_jump = Some(value.into()),
        "serveraliveinterval" => parsed.has_server_alive_interval = true,
        "serveralivecountmax" => parsed.has_server_alive_count_max = true,
        "tcpkeepalive" => parsed.has_tcp_keep_alive = true,
        _ => {}
    }
}

fn set_destination(parsed: &mut ParsedSshArgs, raw: &str, idx: usize) {
    parsed.destination = Some(raw.to_string());
    parsed.destination_index = Some(idx);

    let stripped = raw.strip_prefix("ssh://").unwrap_or(raw);
    let (user_part, host_port) = match stripped.rsplit_once('@') {
        Some((u, hp)) => (Some(u), hp),
        None => (None, stripped),
    };

    if parsed.user.is_none() {
        if let Some(u) = user_part {
            if !u.is_empty() {
                parsed.user = Some(u.to_string());
            }
        }
    }

    // Handle ssh://host:port (avoid splitting raw IPv6 literals unless bracketed)
    if raw.starts_with("ssh://") {
        if let Some((h, p)) = host_port.rsplit_once(':') {
            if let Ok(port_num) = p.parse::<u16>() {
                parsed.host = Some(h.trim_matches(['[', ']']).to_string());
                if parsed.port.is_none() {
                    parsed.port = Some(port_num);
                }
                return;
            }
        }
    }

    parsed.host = Some(host_port.to_string());
}

/// Build the final argument vector with keepalive `-o` options injected right before the destination.
pub fn inject_keepalive_args(
    original: &[String],
    parsed: &ParsedSshArgs,
    keepalive: &KeepaliveConfig,
) -> Vec<String> {
    if !keepalive.enabled || parsed.passthrough_only || parsed.destination_index.is_none() {
        return original.to_vec();
    }

    let mut extra = Vec::new();
    if !parsed.has_server_alive_interval && keepalive.server_alive_interval > 0 {
        extra.push("-o".to_string());
        extra.push(format!(
            "ServerAliveInterval={}",
            keepalive.server_alive_interval
        ));
    }
    if !parsed.has_server_alive_count_max && keepalive.server_alive_count_max > 0 {
        extra.push("-o".to_string());
        extra.push(format!(
            "ServerAliveCountMax={}",
            keepalive.server_alive_count_max
        ));
    }
    if !parsed.has_tcp_keep_alive {
        extra.push("-o".to_string());
        extra.push(format!(
            "TCPKeepAlive={}",
            if keepalive.tcp_keep_alive {
                "yes"
            } else {
                "no"
            }
        ));
    }

    let insert_at = parsed.destination_index.unwrap();
    let mut out = Vec::with_capacity(original.len() + extra.len());
    out.extend_from_slice(&original[..insert_at]);
    out.extend(extra);
    out.extend_from_slice(&original[insert_at..]);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn to_vec(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn parses_vscode_remote_ssh_invocation() {
        let args = to_vec(&[
            "-T",
            "-D",
            "54321",
            "-o",
            "ConnectTimeout=15",
            "-p",
            "2222",
            "gilgamesh@10.0.0.5",
            "bash",
        ]);
        let parsed = parse_ssh_args(&args);
        assert!(!parsed.passthrough_only);
        assert_eq!(parsed.user.as_deref(), Some("gilgamesh"));
        assert_eq!(parsed.host.as_deref(), Some("10.0.0.5"));
        assert_eq!(parsed.port, Some(2222));
        assert_eq!(parsed.destination_index, Some(7));

        let ka = KeepaliveConfig {
            enabled: true,
            ..KeepaliveConfig::default()
        };
        let injected = inject_keepalive_args(&args, &parsed, &ka);
        assert_eq!(injected[7], "-o");
        assert_eq!(injected[8], "ServerAliveInterval=60");
        assert_eq!(injected[13], "gilgamesh@10.0.0.5");
        assert_eq!(injected[14], "bash");

        // When keepalive is disabled (default), args are untouched
        let untouched = inject_keepalive_args(&args, &parsed, &KeepaliveConfig::default());
        assert_eq!(untouched, args);
    }

    #[test]
    fn version_check_is_passthrough() {
        let args = to_vec(&["-V"]);
        let parsed = parse_ssh_args(&args);
        assert!(parsed.passthrough_only);
        assert_eq!(
            inject_keepalive_args(&args, &parsed, &KeepaliveConfig::default()),
            args
        );
    }

    #[test]
    fn respects_existing_keepalive_flags() {
        let args = to_vec(&["-o", "ServerAliveInterval=30", "my-server"]);
        let parsed = parse_ssh_args(&args);
        assert!(parsed.has_server_alive_interval);
        let ka = KeepaliveConfig {
            enabled: true,
            ..KeepaliveConfig::default()
        };
        let injected = inject_keepalive_args(&args, &parsed, &ka);
        assert!(!injected
            .iter()
            .any(|a| a.starts_with("ServerAliveInterval=60")));
        assert!(injected.iter().any(|a| a == "ServerAliveCountMax=3"));
    }
}
