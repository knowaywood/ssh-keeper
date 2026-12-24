//! Forward SSH diagnostics immediately, including unterminated prompts. Only
//! retain a bounded line and a classified failure, never a session transcript.
use std::io::{Read, Write};

#[derive(Debug, PartialEq)]
pub enum Failure {
    Denied(String),
    Other(&'static str),
}

fn classify(line: &str) -> Option<Failure> {
    let line = line.trim_end();
    if let Some((identity, methods)) = line.split_once(": Permission denied (") {
        if let Some(methods) = methods.strip_suffix(").") {
            if !methods.split(',').any(|m| m == "password") {
                return Some(Failure::Other(
                    "Server did not offer password authentication.",
                ));
            }
            return Some(Failure::Denied(identity.to_owned()));
        }
    }
    let message = if line.contains("REMOTE HOST IDENTIFICATION HAS CHANGED") {
        "Host key changed. Verify the fingerprint with the administrator."
    } else if line.contains("Host key verification failed") {
        "Host key verification failed. Check the trusted fingerprint."
    } else if line.contains("Could not resolve hostname") {
        "Could not resolve the host. Check the name and DNS."
    } else if line.contains("Connection timed out") {
        "Connection timed out. Check the network and VPN."
    } else if line.contains("Connection refused") {
        "Connection refused. Check the SSH service and port."
    } else if line.contains("No route to host") || line.contains("Network is unreachable") {
        "Host unreachable. Check routing and VPN."
    } else if line.contains("Too many authentication failures") {
        "Authentication limit reached. Check the account and configured keys."
    } else if line.contains("Bad configuration option") {
        "Check the SSH configuration file."
    } else {
        return None;
    };
    Some(Failure::Other(message))
}

pub fn relay(
    mut input: impl Read,
    mut output: impl Write,
    mut recorder: Option<crate::record::Recorder>,
    worker: &mut Option<std::thread::JoinHandle<()>>,
) -> std::io::Result<Option<Failure>> {
    let mut failure = None;
    let mut authenticated = false;
    let mut line = Vec::new();
    let mut bytes = [0; 8192];
    loop {
        let len = input.read(&mut bytes)?;
        if len == 0 {
            break;
        }
        output.write_all(&bytes[..len])?;
        output.flush()?;
        for &byte in &bytes[..len] {
            if byte == b'\n' {
                if line.len() < 2048 {
                    if let Ok(text) = std::str::from_utf8(&line) {
                        // Do not reinterpret remote command stderr as a login failure.
                        if !authenticated
                            && !recorder.as_ref().is_some_and(|r| r.gateway_result(text))
                        {
                            if let Some(next) = classify(text) {
                                if matches!(next, Failure::Denied(_)) {
                                    recorder = None;
                                }
                                failure = Some(next);
                            }
                            if text.starts_with("Authenticated to ")
                                && text.trim_end().ends_with("\".")
                            {
                                authenticated = true;
                                failure = None;
                            }
                            crate::record::Recorder::observe(&mut recorder, text, worker);
                        }
                    }
                }
                line.clear();
            } else if line.len() < 2048 {
                line.push(byte);
            }
        }
    }
    Ok(failure)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn preserves_stderr_and_only_recognizes_specific_denials() {
        let data = b"\xff\nuser@host: Permission denied (publickey,password).\r\ntrailing";
        let mut out = Vec::new();
        assert_eq!(
            relay(&data[..], &mut out, None, &mut None).unwrap(),
            Some(Failure::Denied("user@host".into()))
        );
        assert_eq!(out, data);
        for line in [
            "Permission denied, please try again.",
            "user@host: Permission denied (publickey).",
            "ssh: connect to host server port 22: Connection refused",
            "Host key verification failed.",
        ] {
            assert!(!matches!(classify(line), Some(Failure::Denied(_))));
        }
    }
}
