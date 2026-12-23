use std::net::{TcpStream, ToSocketAddrs};
#[cfg(feature = "desktop")]
use std::process::Command;
use std::time::{Duration, Instant};

#[cfg(feature = "desktop")]
use anyhow::{Context, Result};

#[cfg(feature = "desktop")]
use crate::model::HostProfile;

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct ConnectionTestResult {
    pub reachable: bool,
    pub latency_ms: Option<u64>,
    pub message: String,
}

/// Test TCP reachability to `hostname:port` with a timeout.
pub fn test_tcp_connection(hostname: &str, port: u16, timeout_secs: u64) -> ConnectionTestResult {
    let addr_str = format!("{hostname}:{port}");
    let start = Instant::now();
    let addrs = match (hostname, port).to_socket_addrs() {
        Ok(iter) => iter.collect::<Vec<_>>(),
        Err(e) => {
            return ConnectionTestResult {
                reachable: false,
                latency_ms: None,
                message: format!("DNS resolution failed: {e}"),
            };
        }
    };

    if addrs.is_empty() {
        return ConnectionTestResult {
            reachable: false,
            latency_ms: None,
            message: format!("Unable to resolve host: {hostname}"),
        };
    }

    let timeout = Duration::from_secs(timeout_secs.max(1));
    for addr in addrs {
        if TcpStream::connect_timeout(&addr, timeout).is_ok() {
            let ms = start.elapsed().as_millis() as u64;
            return ConnectionTestResult {
                reachable: true,
                latency_ms: Some(ms),
                message: format!("TCP port {port} reachable ({ms} ms)"),
            };
        }
    }

    ConnectionTestResult {
        reachable: false,
        latency_ms: None,
        message: format!("Connection to {addr_str} timed out or refused (>{timeout_secs}s)"),
    }
}

/// Launch VS Code Remote-SSH directly to a managed host.
#[cfg(feature = "desktop")]
pub fn launch_in_vscode(host: &HostProfile) -> Result<()> {
    let remote_arg = format!("ssh-remote+{}", host.alias);
    let mut args = vec!["--remote".to_string(), remote_arg];
    if let Some(ref folder) = host.remote_path {
        let trimmed = folder.trim();
        if !trimmed.is_empty() {
            args.push(trimmed.to_string());
        }
    }

    #[cfg(target_os = "windows")]
    {
        // On Windows, `code` is usually `code.cmd`; invoke via cmd /C directly.
        Command::new("cmd")
            .args(["/C", "code"])
            .args(&args)
            .spawn()
            .context("Failed to launch VS Code. Make sure `code` is available in PATH.")?;
        return Ok(());
    }

    #[cfg(not(target_os = "windows"))]
    {
        Command::new("code")
            .args(&args)
            .spawn()
            .context("Failed to launch VS Code. Make sure `code` is installed and in PATH.")?;
        Ok(())
    }
}

/// Open an interactive OS terminal running `ssh-keeper-proxy <alias>` (or system `ssh`).
#[cfg(feature = "desktop")]
pub fn launch_in_terminal(host: &HostProfile, wrapper_path: Option<&str>) -> Result<()> {
    let ssh_bin = wrapper_path.unwrap_or("ssh");

    #[cfg(target_os = "windows")]
    {
        // Prefer Windows Terminal (`wt`), fallback to `cmd /K`.
        let wt_res = Command::new("wt")
            .args(["new-tab", ssh_bin, &host.alias])
            .spawn();
        if wt_res.is_ok() {
            return Ok(());
        }
        Command::new("cmd")
            .args(["/C", "start", "cmd", "/K", ssh_bin, &host.alias])
            .spawn()
            .context("Failed to launch Windows terminal")?;
        return Ok(());
    }

    #[cfg(target_os = "macos")]
    {
        let ssh_cmd = format!(
            "'{}' '{}'",
            ssh_bin.replace('\'', "'\\''"),
            host.alias.replace('\'', "'\\''")
        );
        let script = format!(
            "tell application \"Terminal\"\nactivate\ndo script \"{}\"\nend tell",
            ssh_cmd.replace('\\', "\\\\").replace('"', "\\\"")
        );
        Command::new("osascript")
            .args(["-e", &script])
            .spawn()
            .context("Failed to launch macOS Terminal.app")?;
        return Ok(());
    }

    #[cfg(all(unix, not(target_os = "macos")))]
    {
        let candidates: &[(&str, &[&str])] = &[
            ("x-terminal-emulator", &["-e"]),
            ("gnome-terminal", &["--"]),
            ("konsole", &["-e"]),
            ("alacritty", &["-e"]),
            ("kitty", &[]),
            ("xterm", &["-e"]),
        ];
        for (term, prefix) in candidates {
            let mut cmd = Command::new(term);
            cmd.args(*prefix).arg(ssh_bin).arg(&host.alias);
            if cmd.spawn().is_ok() {
                return Ok(());
            }
        }
        Err(anyhow::anyhow!(
            "No supported Linux terminal emulator found (e.g. gnome-terminal, konsole, xterm)"
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    #[test]
    fn tcp_test_detects_open_local_port() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let res = test_tcp_connection("127.0.0.1", port, 2);
        assert!(res.reachable);
        assert!(res.latency_ms.is_some());
    }
}
