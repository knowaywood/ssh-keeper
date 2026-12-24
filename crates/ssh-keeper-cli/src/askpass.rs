use std::{
    collections::{BTreeMap, BTreeSet},
    env,
    fs::{self, File},
    io::{Seek, Write},
    path::Path,
    process::Command,
};

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use ssh_keeper_core::{auth::AuthGate, ConfigStore, HostProfile, PasswordVault};

use crate::{prompt, ENV_ASKPASS_MODE, ENV_ORIG_ASKPASS, ENV_STATE_FILE};

#[derive(Default, Serialize, Deserialize)]
pub struct Session {
    id: u64,
    allowed: BTreeSet<String>,
    recovery: Option<(String, u64, ssh_keeper_core::VaultBackendMode)>,
    attempts: BTreeMap<String, Option<u64>>,
    #[serde(default)]
    last_fill: Option<(String, ssh_keeper_core::VaultBackendMode)>,
    cancelled: bool,
    pending: Option<Vec<u8>>,
}

impl Session {
    pub fn new(
        store: &ConfigStore,
        target: Option<&HostProfile>,
        jump: Option<&str>,
    ) -> Result<Self> {
        let mut session = Self {
            id: rand::random(),
            ..Self::default()
        };
        if let Some(target) = target {
            session.allowed.insert(target.credential_key());
        }
        for hop in jump
            .unwrap_or_default()
            .split(',')
            .filter(|s| !s.is_empty() && *s != "none")
        {
            let (user, address) = hop
                .rsplit_once('@')
                .map_or((None, hop), |(u, h)| (Some(u), h));
            let (host, port) = match address.rsplit_once(':') {
                Some((host, port)) if !host.contains(':') || host.ends_with(']') => {
                    let Ok(port) = port.parse::<u16>() else {
                        continue;
                    };
                    (host, Some(port))
                }
                _ => (address, None),
            };
            if let Some(profile) =
                store.find_host_by_target(host.trim_matches(['[', ']']), user, port)?
            {
                session.allowed.insert(profile.credential_key());
            }
        }
        Ok(session)
    }

    // Only the unambiguous OpenSSH password prompt can use stored credentials.
    // Keyboard-interactive prompts (including "(user@host) Password:") are manual.
    fn identify(&self, prompt: &str) -> Option<String> {
        let identity = prompt.trim_end().strip_suffix("'s password:")?;
        self.resolve(identity)
    }

    fn resolve(&self, identity: &str) -> Option<String> {
        let (user, host) = identity.rsplit_once('@')?;
        if user.is_empty() || host.is_empty() || identity.chars().any(char::is_whitespace) {
            return None;
        }
        let mut matches = self.allowed.iter().filter(|key| {
            key.rsplit_once(':')
                .and_then(|(id, _)| id.rsplit_once('@'))
                .is_some_and(|(u, h)| u == user && h.eq_ignore_ascii_case(host))
        });
        let key = matches.next()?;
        matches.next().is_none().then(|| key.clone())
    }

    pub fn denied(&self, store: &ConfigStore, identity: &str) -> Result<()> {
        if let Some(key) = self.resolve(identity) {
            if let Some(Some(revision)) = self.attempts.get(&key) {
                AuthGate::acquire(store, &key)?.reject(*revision)?;
            } else if self.attempts.get(&key) == Some(&None) {
                let mut gate = AuthGate::acquire(store, &key)?;
                if gate.is_paused() {
                    gate.defer(30)?;
                }
            }
        }
        Ok(())
    }

    fn ask(&mut self, text: &str, store: &ConfigStore) -> Result<Option<String>> {
        if self.cancelled {
            return Ok(None);
        }
        let settings = store.load()?.settings;
        let confirm = env::var("SSH_ASKPASS_PROMPT").as_deref() == Ok("confirm");
        if confirm || text.contains("(yes/no") || text.contains("continue connecting") {
            if settings.auto_accept_host_key
                && text
                    .trim_start()
                    .starts_with("Are you sure you want to continue connecting (yes/no")
                && !text.contains("CHANGED")
            {
                return Ok(Some("yes".into()));
            }
            return manual(text, true);
        }
        let Some(key) = self.identify(text) else {
            return manual(text, false);
        };
        let mut gate = AuthGate::acquire(store, &key)?;
        let previous = self.attempts.get(&key).copied();
        if previous.is_none() && gate.quiet() {
            eprintln!("[ssh-keeper] Login paused after cancellation or failed retry. Retry in 30 seconds.");
            return Ok(None);
        }
        gate.begin(self.id)?;
        if let Some(Some(revision)) = previous {
            // Another password request is enough to stop autofill, but is not
            // proof that the password is invalid (e.g. server policy).
            if gate.revision() != revision {
                eprintln!("[ssh-keeper] Credentials changed. Reconnect to use the new password.");
                return Ok(None);
            }
            gate.reject(revision)?;
            eprintln!("[ssh-keeper] Autofill paused. Update the password in SSH Keeper.");
        } else if previous.is_none() && !gate.is_paused() {
            let vault = PasswordVault::new(store.clone(), settings.vault_backend);
            match vault.get_password(&key) {
                Ok(Some(pw)) if !pw.is_empty() => {
                    self.last_fill = Some((key.clone(), settings.vault_backend));
                    self.attempts.insert(key, Some(gate.revision()));
                    return Ok(Some(pw));
                }
                Err(_) => eprintln!("[ssh-keeper] Vault unavailable. Manual login only."),
                _ => {}
            }
        }
        if gate.is_paused() {
            if previous == Some(None) {
                gate.defer(30)?;
                eprintln!("[ssh-keeper] Password retry limit reached. Wait 30 seconds before reconnecting.");
                return Ok(None);
            }
            self.recovery = Some((key.clone(), gate.revision(), settings.vault_backend));
        }
        self.attempts.insert(key, None);
        let answer = manual(text, false)?;
        if answer.is_none() {
            gate.defer(30)?;
        }
        Ok(answer)
    }
}

pub fn release(path: &Path, store: &ConfigStore) -> Result<()> {
    let file = File::open(path)?;
    file.lock_shared()?;
    let session: Session = serde_json::from_reader(file)?;
    for key in session.attempts.keys() {
        AuthGate::acquire(store, key)?.release(session.id)?;
    }
    Ok(())
}

pub fn pending(
    path: &Path,
    store: &ConfigStore,
    authenticated: Option<&str>,
) -> Result<Option<Vec<u8>>> {
    let mut file = File::options().read(true).write(true).open(path)?;
    file.lock()?;
    let mut session: Session = serde_json::from_reader(&file)?;
    if let Some((key, backend)) = session.last_fill.as_ref() {
        if !session.cancelled && authenticated == Some(key.as_str()) {
            if let Some(Some(revision)) = session.attempts.get(key) {
                AuthGate::acquire(store, key)?.accept(session.id, *revision, *backend)?;
            }
        }
    }
    let pending = session.pending.take();
    if pending.is_some() {
        file.rewind()?;
        file.set_len(0)?;
        serde_json::to_writer(&mut file, &session)?;
    }
    Ok(pending)
}

pub fn run() -> Result<i32> {
    let text = env::args().nth(1).unwrap_or_default();
    let path = env::var_os(ENV_STATE_FILE).context("Missing login session")?;
    let mut file = File::options().read(true).write(true).open(path)?;
    file.try_lock().context("Another prompt is active")?;
    let mut session: Session = serde_json::from_reader(&file)?;
    session.pending = None;
    session.last_fill = None;
    session.recovery = None;
    let result = session.ask(&text, &ConfigStore::default_store()?);
    if !matches!(result, Ok(Some(_))) {
        session.cancelled = true;
    }
    if let Ok(Some(reply)) = &result {
        let autofilled = session
            .identify(&text)
            .is_some_and(|key| matches!(session.attempts.get(&key), Some(Some(_))));
        if !autofilled && env::var_os("SSH_ASKPASS_PROMPT").is_none() {
            session.pending = crate::record::seal(&text, reply, session.recovery.take());
        }
    }
    file.rewind()?;
    file.set_len(0)?;
    serde_json::to_writer(&mut file, &session)?;
    file.flush()?;
    if let Some(reply) = result? {
        println!("{reply}");
        Ok(0)
    } else {
        Ok(1)
    }
}

fn manual(text: &str, confirm: bool) -> Result<Option<String>> {
    // Cancellation and failure of an existing upstream helper are terminal.
    // A fallback dialog is only appropriate when no helper was configured.
    let answer = if let Some(program) = env::var_os(ENV_ORIG_ASKPASS) {
        let out = Command::new(program)
            .arg(text)
            .env_remove(crate::record::KEY_ENV)
            .env_remove(ENV_ASKPASS_MODE)
            .env_remove(ENV_STATE_FILE)
            .env_remove(ENV_ORIG_ASKPASS)
            .env_remove("SSH_ASKPASS")
            .output()
            .context("Could not open the configured SSH prompt")?;
        if !out.status.success() {
            return Ok(None);
        }
        String::from_utf8(out.stdout)?
            .trim_end_matches(['\r', '\n'])
            .to_owned()
    } else if confirm {
        if !prompt::prompt_yes_no("SSH Keeper - Confirmation", text)? {
            return Ok(None);
        }
        "yes".into()
    } else {
        prompt::prompt_password("SSH Keeper - SSH prompt", text)?.unwrap_or_default()
    };
    Ok((!answer.is_empty() && !answer.contains(['\r', '\n'])).then_some(answer))
}

pub fn record_denial(path: &Path, store: &ConfigStore, identity: &str) -> Result<()> {
    let session: Session = serde_json::from_slice(&fs::read(path)?)?;
    session.denied(store, identity)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn never_use_target_for_an_unknown_challenge() {
        let mut s = Session::default();
        s.allowed.insert("user@host:2222".into());
        for text in [
            "Password:",
            "(user@host) Password:",
            "OTP:",
            "user@host's verification code:",
            "Enter passphrase for key 'key':",
            "user@jump's password:",
            "USER@host's password:",
            "Change password for user@host's password:",
        ] {
            assert!(s.identify(text).is_none());
        }
        assert_eq!(
            s.identify("user@HOST's password: ").as_deref(),
            Some("user@host:2222")
        );
        s.allowed.insert("user@host:22".into());
        assert!(s.identify("user@host's password:").is_none());
    }
}
