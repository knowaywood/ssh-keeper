//! Only the first direct OpenSSH authentication result can consume a pending
//! response. Remote command exit codes say nothing about password acceptance.
use aes_gcm::{
    aead::{Aead, KeyInit},
    Aes256Gcm, Nonce,
};
use anyhow::{Context, Result};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use chrono::Utc;
use ssh_keeper_core::{ssh_args::ParsedSshArgs, ConfigStore, HostProfile};
use std::{env, path::PathBuf, process::Command};

type Recovery = (String, u64, ssh_keeper_core::VaultBackendMode);
type Response = (String, String, String, Option<Recovery>);

pub const KEY_ENV: &str = "SSH_KEEPER_SESSION_KEY";

fn valid(s: &str) -> bool {
    !s.is_empty()
        && !s.starts_with('-')
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-:".contains(&b))
}

// The session file holds only ciphertext. Use a fresh nonce for each retry.
pub fn seal(prompt: &str, answer: &str, recovery: Option<Recovery>) -> Option<Vec<u8>> {
    let identity = prompt.trim_end().strip_suffix("'s password:")?;
    let (user, host) = identity.split_once('@')?;
    if !valid(user) || !valid(host) {
        return None;
    }
    let key = B64.decode(env::var(KEY_ENV).ok()?).ok()?;
    let cipher = Aes256Gcm::new_from_slice(&key).ok()?;
    let nonce = rand::random::<[u8; 12]>();
    let data = serde_json::to_vec(&(user, host, answer, recovery)).ok()?;
    let mut sealed = nonce.to_vec();
    sealed.extend(
        cipher
            .encrypt(Nonce::from_slice(&nonce), data.as_slice())
            .ok()?,
    );
    Some(sealed)
}

pub struct Recorder {
    key: [u8; 32],
    args: ParsedSshArgs,
    store: ConfigStore,
    path: PathBuf,
    expected: Option<String>,
    proxied: bool,
}
impl Recorder {
    pub fn new(
        cmd: &mut Command,
        args: ParsedSshArgs,
        store: ConfigStore,
        path: PathBuf,
        expected: Option<String>,
        record: bool,
        proxied: bool,
    ) -> Self {
        let key = rand::random::<[u8; 32]>();
        if record {
            cmd.env(KEY_ENV, B64.encode(key));
        }
        Self {
            key,
            args,
            store,
            path,
            expected,
            proxied,
        }
    }

    // OpenSSH may relay a gateway's diagnostics before authenticating the target.
    pub fn gateway_result(&self, line: &str) -> bool {
        self.proxied
            && line.starts_with("Authenticated to ")
            && !line.contains(" (via proxy) using ")
    }

    pub fn observe(
        slot: &mut Option<Self>,
        line: &str,
        worker: &mut Option<std::thread::JoinHandle<()>>,
    ) {
        if line.starts_with("Authenticated using ") {
            // Partial success requires another factor. Do not commit this response.
            *slot = None;
            return;
        }
        if !line.starts_with("Authenticated to ") {
            return;
        }
        if let Some(rec) = slot.take() {
            let line = line.trim_end().to_owned();
            // A native confirmation dialog must never block the SSH stderr pipe.
            *worker = Some(std::thread::spawn(move || {
                if let Err(err) = rec.finish(&line) {
                    eprintln!("[ssh-keeper] Could not record login: {err}");
                }
            }));
        }
    }

    // OpenSSH includes the port for direct connections. With ProxyJump
    // the configured target and the matching askpass attempt identify it.
    fn password_endpoint<'a>(&self, line: &'a str) -> Option<(&'a str, Option<u16>)> {
        let destination = line
            .strip_prefix("Authenticated to ")?
            .strip_suffix(") using \"password\".")?;
        let (host, endpoint) = destination.rsplit_once(" (")?;
        if self.proxied {
            return (endpoint == "via proxy").then_some((host, None));
        }
        let (ip, actual) = endpoint.strip_prefix('[')?.rsplit_once("]:")?;
        ip.parse::<std::net::IpAddr>().ok()?;
        let port = actual.parse::<u16>().ok()?;
        (port != 0 && self.args.port.is_none_or(|p| p == port)).then_some((host, Some(port)))
    }

    fn authenticated_target(&self, name: &str, actual_port: Option<u16>) -> Option<&str> {
        let key = self.expected.as_deref()?;
        let (identity, port) = key.rsplit_once(':')?;
        let (user, host) = identity.rsplit_once('@')?;
        let port = port.parse::<u16>().ok()?;
        (host.eq_ignore_ascii_case(name)
            && self.args.user.as_deref().is_none_or(|u| u == user)
            && actual_port.or(self.args.port).is_none_or(|p| p == port))
        .then_some(key)
    }

    fn finish(self, line: &str) -> Result<()> {
        let endpoint = self.password_endpoint(line);
        let authenticated = endpoint.and_then(|(host, port)| self.authenticated_target(host, port));
        let pending = crate::askpass::pending(&self.path, &self.store, authenticated);
        crate::askpass::release(&self.path, &self.store)?;
        // Recording a typed response still requires a direct, explicit endpoint.
        let (Some(blob), Some((host, Some(port))), Some(alias)) =
            (pending?, endpoint, self.args.host)
        else {
            return Ok(());
        };
        if !valid(&alias) || !valid(host) {
            return Ok(());
        }
        let Some((nonce, data)) = blob.split_at_checked(12) else {
            return Ok(());
        };
        let cipher = Aes256Gcm::new((&self.key).into());
        let plain = cipher
            .decrypt(Nonce::from_slice(nonce), data)
            .ok()
            .context("Invalid login response")?;
        let (user, name, password, recovery): Response = serde_json::from_slice(&plain)?;
        if !host.eq_ignore_ascii_case(&name) || self.args.user.is_some_and(|u| u != user) {
            return Ok(());
        }
        if self.expected.is_none() && !alias.eq_ignore_ascii_case(host) {
            // An unknown alias may resolve to a different endpoint via SSH config.
            // Import it first so the actual destination can be checked.
            return Ok(());
        }
        let key = format!("{user}@{host}:{port}");
        if self.expected.as_ref().is_some_and(|expected| {
            !expected.eq_ignore_ascii_case(&key) || !expected.starts_with(&format!("{user}@"))
        }) {
            return Ok(());
        }
        if let Some((original, revision, backend)) = recovery {
            if self.expected.as_ref() != Some(&original)
                || !original.eq_ignore_ascii_case(&key)
                || !self.store.load()?.settings.auto_record_passwords
            {
                return Ok(());
            }
            if crate::prompt::prompt_yes_no("SSH Keeper - Update saved password",
                &format!("Password authentication succeeded for {original}. Replace the saved password and resume autofill for all aliases?"))? {
                self.store.update_after_confirmation(&original,&password,revision,backend)?;
            }
            return Ok(());
        }
        let now = Utc::now();
        self.store.record_first_login(
            HostProfile {
                alias,
                hostname: host.into(),
                user,
                port,
                identity_file: None,
                certificate_file: None,
                proxy_jump: None,
                remote_path: None,
                notes: None,
                keepalive: None,
                created_at: now,
                updated_at: now,
            },
            &password,
        )
    }
}
