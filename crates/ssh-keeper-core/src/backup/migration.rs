use super::{keys, Entry, LIMIT};
use crate::{AppSettings, KeepaliveConfig, ThemeMode};
use anyhow::{ensure, Context, Result};
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    fs,
    io::{Read, Write},
    path::{Component, Path},
};

const DEFAULTS: &[&str] = &[
    "id_ed25519",
    "id_ed25519_sk",
    "id_ecdsa",
    "id_ecdsa_sk",
    "id_rsa",
    "id_dsa",
    "id_xmss",
];

#[derive(Default, Deserialize)]
#[serde(default)]
pub struct ExportOptions {
    pub keys: bool,
    pub defaults: bool,
    pub known_hosts: bool,
    pub keepalive: bool,
    pub preferences: bool,
    pub manual: bool,
    pub omit_passwords: bool,
}

#[derive(Default, Deserialize)]
#[serde(default)]
pub struct ImportOptions {
    pub defaults: bool,
    pub known_hosts: bool,
    pub keepalive: bool,
    pub preferences: bool,
    pub manual: bool,
    pub switch_keys: Vec<String>,
    pub use_backup_alias: Vec<String>,
    pub keep_both: Vec<String>,
    pub skip_repairs: bool,
    pub skip_passwords: bool,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Extras {
    pub defaults: BTreeMap<String, keys::Identity>,
    #[serde(skip_serializing_if = "BTreeMap::is_empty")]
    pub default_certificates: BTreeMap<String, String>,
    pub known_hosts: Option<String>,
    pub keepalive: Option<KeepaliveConfig>,
    pub preferences: Option<Preferences>,
    pub manual: BTreeMap<String, String>,
}

#[derive(Serialize, Deserialize)]
pub(super) struct Preferences {
    pub theme: ThemeMode,
    pub tray_mode: bool,
    pub auto_record_passwords: bool,
    pub auto_accept_host_key: bool,
}

pub(super) fn read(path: &Path) -> Result<String> {
    if !path.try_exists()? {
        return Ok(String::new());
    }
    ensure!(path.is_file(), "Expected a file at {}", path.display());
    let mut text = String::new();
    fs::File::open(path)?
        .take(LIMIT as u64 + 1)
        .read_to_string(&mut text)?;
    ensure!(text.len() <= LIMIT, "File exceeds 16 MiB");
    Ok(text)
}

fn safe_path(name: &str) -> bool {
    !name.is_empty()
        && !name.contains(['\\', ':', '\0'])
        && Path::new(name)
            .components()
            .all(|p| matches!(p, Component::Normal(_)))
}

// Permit simple wildcard file names, never follow includes outside ~/.ssh.
fn config_files(ssh: &Path) -> Result<BTreeMap<String, String>> {
    use crate::ssh_config::{BLOCK_END, BLOCK_START};
    let mut files = BTreeMap::new();
    let mut pending = vec!["config".to_owned()];
    let mut total = 0;
    while let Some(name) = pending.pop() {
        if files.contains_key(&name) {
            continue;
        }
        let path = ssh.join(&name);
        if !path.try_exists()? {
            continue;
        }
        ensure!(
            path.canonicalize()?.starts_with(ssh.canonicalize()?),
            "Include outside ~/.ssh: {name}"
        );
        let mut text = read(&path)?;
        if name == "config" && (text.contains(BLOCK_START) || text.contains(BLOCK_END)) {
            let start = text
                .find(BLOCK_START)
                .context("Missing managed start marker")?;
            let end = text.find(BLOCK_END).context("Missing managed end marker")?;
            ensure!(
                start < end
                    && text.rfind(BLOCK_START) == Some(start)
                    && text.rfind(BLOCK_END) == Some(end),
                "Invalid SSH Keeper markers"
            );
            text.replace_range(start..end + BLOCK_END.len(), "");
        }
        if text.trim().is_empty() {
            continue;
        }
        ensure!(
            !text.contains("PRIVATE KEY-----"),
            "Refusing private key data in manual configuration"
        );
        total += text.len();
        ensure!(
            total <= LIMIT && files.len() < 256,
            "Too many or oversized SSH configuration files"
        );
        for line in text.lines() {
            let mut parts = line
                .split('#')
                .next()
                .unwrap_or("")
                .split([' ', '\t', '='])
                .filter(|p| !p.is_empty());
            if !parts
                .next()
                .is_some_and(|p| p.eq_ignore_ascii_case("Include"))
            {
                continue;
            }
            for raw in parts {
                ensure!(
                    !raw.starts_with(['"', '\'']) || raw.ends_with(['"', '\'']) && raw.len() > 1,
                    "Quoted Include paths with spaces are unsupported"
                );
                let raw = raw.trim_matches(['"', '\'']);
                let pattern = raw.strip_prefix("~/.ssh/").unwrap_or(raw);
                let pattern = Path::new(pattern)
                    .strip_prefix(ssh)
                    .unwrap_or(Path::new(pattern));
                let name = pattern.to_str().context("Invalid Include path")?;
                ensure!(
                    safe_path(name) && !name.contains(['[', ']', '?', '%', '$']),
                    "Unsupported Include: {raw}"
                );
                if name.contains('*') {
                    let parent = pattern.parent().context("Invalid Include")?;
                    let mask = pattern.file_name().unwrap().to_str().unwrap();
                    ensure!(
                        name.matches('*').count() == 1 && mask.contains('*'),
                        "Only one wildcard in an Include filename is supported"
                    );
                    let (prefix, suffix) = mask.split_once('*').unwrap();
                    let dir = ssh.join(parent);
                    if !dir.try_exists()? {
                        continue;
                    }
                    ensure!(
                        dir.canonicalize()?.starts_with(ssh.canonicalize()?),
                        "Include outside ~/.ssh"
                    );
                    for item in fs::read_dir(dir)? {
                        let item = item?;
                        let file = item
                            .file_name()
                            .into_string()
                            .map_err(|_| anyhow::anyhow!("Invalid Include filename"))?;
                        if file.starts_with(prefix)
                            && file.ends_with(suffix)
                            && item.path().is_file()
                        {
                            pending.push(parent.join(file).to_string_lossy().replace('\\', "/"));
                        }
                    }
                } else {
                    pending.push(name.to_owned());
                }
                ensure!(pending.len() <= 512, "Too many Include files");
            }
        }
        files.insert(name, text);
    }
    Ok(files)
}

impl Extras {
    pub fn collect(
        home: &Path,
        settings: &AppSettings,
        options: &ExportOptions,
        keys: &mut keys::Collector,
    ) -> Result<Self> {
        let ssh = home.join(".ssh");
        let mut extra = Self::default();
        if options.defaults {
            for &name in DEFAULTS {
                let path = ssh.join(name);
                if path.try_exists()? {
                    extra.defaults.insert(name.into(), keys.load(&path, None)?);
                    if let Some(cert) = keys.certificate(Some(&path), None, home)? {
                        extra.default_certificates.insert(name.into(), cert);
                    }
                }
            }
        }
        if options.known_hosts {
            let text = read(&ssh.join("known_hosts"))?;
            if !text.is_empty() {
                extra.known_hosts = Some(text);
            }
        }
        if options.manual {
            extra.manual = config_files(&ssh)?;
        }
        if options.keepalive {
            extra.keepalive = Some(settings.default_keepalive.clone());
        }
        if options.preferences {
            extra.preferences = Some(Preferences {
                theme: settings.theme,
                tray_mode: settings.tray_mode,
                auto_record_passwords: settings.auto_record_passwords,
                auto_accept_host_key: settings.auto_accept_host_key,
            });
        }
        Ok(extra)
    }

    pub fn apply(&self, options: &ImportOptions, settings: &mut AppSettings) {
        if options.keepalive {
            if let Some(ka) = &self.keepalive {
                settings.default_keepalive = ka.clone();
            }
        }
        if options.preferences {
            if let Some(p) = &self.preferences {
                settings.theme = p.theme;
                settings.tray_mode = p.tray_mode;
                settings.auto_record_passwords = p.auto_record_passwords;
                settings.auto_accept_host_key = p.auto_accept_host_key;
            }
        }
    }
}

pub(super) fn default_available(ssh: &Path, name: &str) -> Result<bool> {
    ensure!(DEFAULTS.contains(&name), "Invalid default key name");
    for path in [
        ssh.join(name),
        ssh.join(format!("{name}.pub")),
        ssh.join(format!("{name}-cert.pub")),
    ] {
        if path.is_symlink() || path.try_exists()? {
            return Ok(false);
        }
    }
    Ok(true)
}

fn pair<'a>(key: &'a keys::Identity, entries: &'a [Entry]) -> Result<(&'a str, Option<&'a str>)> {
    let identity = match key {
        keys::Identity::Shared(i) => entries
            .get(*i)
            .and_then(|e| e.identity.as_ref())
            .context("Missing shared key")?,
        key => key,
    };
    let keys::Identity::Files { private, public } = identity else {
        anyhow::bail!("Invalid shared key")
    };
    keys::validate(private, public.as_deref())?;
    Ok((private, public.as_deref()))
}

// Never add a second key for the same name and algorithm. Opaque or wildcard
// records cannot be compared reliably with an existing trust database.
pub(super) fn known_plan(local: &str, incoming: &str) -> (Vec<String>, usize) {
    if local.trim().is_empty() {
        // Preserve hashed entries, revocations and CA markers together on a new machine.
        return (
            incoming
                .lines()
                .map(str::trim)
                .filter(|line| !line.is_empty() && !line.starts_with('#'))
                .map(str::to_owned)
                .collect(),
            0,
        );
    }
    let mut records = HashMap::new();
    let mut opaque = false;
    let mut added = Vec::new();
    let mut conflicts = 0;
    let mut seen = HashSet::new();
    for (existing, text) in [(true, local), (false, incoming)] {
        for line in text
            .lines()
            .map(str::trim)
            .filter(|l| !l.is_empty() && !l.starts_with('#'))
        {
            if !seen.insert(line) {
                continue;
            }
            let mut fields = line.split_whitespace();
            let hosts = fields.next().unwrap();
            let Some(kind) = fields.next() else {
                if !existing {
                    conflicts += 1;
                }
                continue;
            };
            let Some(data) = fields.next() else {
                if !existing {
                    conflicts += 1;
                }
                continue;
            };
            let special = hosts.contains(['|', '*', '?', '!', '@']);
            if existing {
                opaque |= special;
            }
            if !existing && (opaque || special) {
                conflicts += 1;
                continue;
            }
            let names: Vec<_> = hosts
                .split(',')
                .map(|n| (n.to_ascii_lowercase(), kind))
                .collect();
            if !existing
                && names
                    .iter()
                    .any(|n| records.get(n).is_some_and(|v| *v != data))
            {
                conflicts += 1;
                continue;
            }
            if !existing && names.iter().all(|n| records.contains_key(n)) {
                continue;
            }
            for n in names {
                records.insert(n, data);
            }
            if !existing {
                added.push(line.to_owned());
            }
        }
    }
    (added, conflicts)
}

#[derive(Serialize, Deserialize, PartialEq)]
pub struct Duplicate {
    pub incoming: String,
    pub local: String,
    pub account: String,
    pub jump: Option<String>,
}

#[derive(Serialize, Deserialize, PartialEq, Default)]
pub struct Preview {
    pub duplicates: Vec<Duplicate>,
    pub new_hosts: Vec<String>,
    pub matching: Vec<String>,
    pub conflicts: Vec<String>,
    pub repairs: Vec<String>,
    pub existing_keys: Vec<String>,
    pub passwords: usize,
    pub kept_passwords: usize,
    pub keys: usize,
    pub certificates: Vec<String>,
    pub defaults: Vec<String>,
    pub kept_defaults: Vec<String>,
    pub known_add: usize,
    pub known_skip: usize,
    pub manual: Vec<String>,
    pub keepalive: Option<KeepaliveConfig>,
    pub preferences: bool,
    pub auto_accept: bool,
}

impl Preview {
    pub(super) fn extras(&mut self, extras: &Extras, home: &Path, entries: &[Entry]) -> Result<()> {
        let ssh = home.join(".ssh");
        for (name, cert) in &extras.default_certificates {
            ensure!(
                extras.defaults.contains_key(name),
                "Missing default key for certificate"
            );
            keys::validate_certificate(cert)?;
        }
        for (name, key) in &extras.defaults {
            pair(key, entries)?;
            if default_available(&ssh, name)? {
                self.defaults.push(name.clone());
            } else {
                self.kept_defaults.push(name.clone());
            }
        }
        if let Some(text) = &extras.known_hosts {
            let path = ssh.join("known_hosts");
            if path.is_symlink() {
                // The writer refuses symlinks. Do not offer a merge that would
                // fail after committing the host list and block other files.
                self.known_skip = known_plan("", text).0.len();
            } else {
                let (lines, conflicts) = known_plan(&read(&path)?, text);
                self.known_add = lines.len();
                self.known_skip = conflicts;
            }
        }
        self.keepalive = extras.keepalive.clone();
        self.preferences = extras.preferences.is_some();
        self.auto_accept = extras
            .preferences
            .as_ref()
            .is_some_and(|p| p.auto_accept_host_key);
        self.manual = extras.manual.keys().cloned().collect();
        ensure!(
            self.manual.len() <= 256 && self.manual.iter().all(|name| safe_path(name)),
            "Invalid manual config paths"
        );
        Ok(())
    }
}

impl Extras {
    pub fn restore_files(
        &self,
        entries: &[Entry],
        home: &Path,
        options: &ImportOptions,
    ) -> Result<String> {
        let ssh = home.join(".ssh");
        let mut report = String::new();
        if options.defaults && !self.defaults.is_empty() {
            let dir = keys::private_dir(home)?;
            let mut restored = 0;
            for (name, key) in &self.defaults {
                if !default_available(&ssh, name)? {
                    continue;
                }
                let (private, public) = pair(key, entries)?;
                let path = dir.path().join(name);
                keys::write(&path, private)?;
                if let Some(text) = public {
                    keys::write(&path.with_extension("pub"), text)?;
                }
                let cert = self.default_certificates.get(name);
                let cert_name = format!("{name}-cert.pub");
                if let Some(text) = cert {
                    keys::validate_certificate(text)?;
                    keys::write(&dir.path().join(&cert_name), text)?;
                }
                // Link into place only after the entire key has been written. Never overwrite.
                if cert.is_some() {
                    fs::hard_link(dir.path().join(&cert_name), ssh.join(&cert_name))?;
                }
                if public.is_some() {
                    fs::hard_link(path.with_extension("pub"), ssh.join(format!("{name}.pub")))?;
                }
                fs::hard_link(&path, ssh.join(name))?;
                restored += 1;
            }
            report += &format!(
                " Restored {restored} default keys, kept {} local key sets.",
                self.defaults.len() - restored
            );
        }
        if options.known_hosts {
            if let Some(text) = &self.known_hosts {
                let dir = keys::private_dir(home)?;
                let path = ssh.join("known_hosts");
                ensure!(
                    !path.is_symlink(),
                    "Cannot merge into a known_hosts symlink"
                );
                let existing = read(&path)?;
                let (lines, conflicts) = known_plan(&existing, text);
                if !lines.is_empty() {
                    let mut file = tempfile::NamedTempFile::new_in(dir.path())?;
                    file.write_all(existing.as_bytes())?;
                    if !existing.is_empty() && !existing.ends_with('\n') {
                        writeln!(file)?;
                    }
                    for line in &lines {
                        writeln!(file, "{line}")?;
                    }
                    file.as_file().sync_all()?;
                    ensure!(
                        !path.is_symlink() && read(&path)? == existing,
                        "known_hosts changed. Retry import."
                    );
                    if path.exists() {
                        fs::copy(&path, dir.path().join("known_hosts.bak"))?;
                        let backup = dir.keep();
                        report += &format!(" Previous known_hosts saved in {}.", backup.display());
                    }
                    file.persist(&path)?;
                }
                report += &format!(" Added {} known_hosts records, skipped {conflicts} conflicts or unverifiable records.",lines.len());
            }
        }
        if options.manual && !self.manual.is_empty() {
            let dir = keys::private_dir(home)?;
            ensure!(self.manual.len() <= 256, "Too many config files");
            for (name, text) in &self.manual {
                ensure!(safe_path(name), "Invalid config path");
                let path = dir.path().join("manual").join(name);
                fs::create_dir_all(path.parent().unwrap())?;
                keys::write(&path, text)?;
            }
            report += &format!(
                " Review inactive SSH configuration in {}.",
                dir.keep().join("manual").display()
            );
        }
        Ok(report)
    }
}
