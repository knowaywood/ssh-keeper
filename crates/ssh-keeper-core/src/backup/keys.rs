use super::{Entry, LIMIT};
use crate::HostProfile;
use anyhow::{ensure, Context, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
};
use zeroize::{Zeroize, Zeroizing};

const MAX_KEY: usize = 256 * 1024;

// A reference points directly to an earlier entry containing the key pair.
#[derive(Serialize, Deserialize)]
pub(super) enum Identity {
    Files {
        private: String,
        public: Option<String>,
    },
    Shared(usize),
}

impl Drop for Identity {
    fn drop(&mut self) {
        if let Self::Files { private, .. } = self {
            private.zeroize();
        }
    }
}

pub(super) fn validate(private: &str, public: Option<&str>) -> Result<()> {
    let kind = private
        .lines()
        .next()
        .and_then(|line| line.strip_prefix("-----BEGIN "))
        .and_then(|line| line.strip_suffix("-----"));
    ensure!(
        private.len() <= MAX_KEY
            && kind.is_some_and(|k| {
                matches!(
                    k,
                    "OPENSSH PRIVATE KEY"
                        | "RSA PRIVATE KEY"
                        | "EC PRIVATE KEY"
                        | "DSA PRIVATE KEY"
                        | "PRIVATE KEY"
                        | "ENCRYPTED PRIVATE KEY"
                ) && private.trim_end().ends_with(&format!("-----END {k}-----"))
            }),
        "Expected an OpenSSH or PEM private key up to 256 KiB"
    );
    if let Some(text) = public {
        ensure!(
            text.len() <= MAX_KEY
                && text.lines().count() == 1
                && ["ssh-", "ecdsa-", "sk-"]
                    .iter()
                    .any(|prefix| text.starts_with(prefix))
                && text.split_whitespace().nth(1).is_some(),
            "Invalid SSH public key"
        );
    }
    Ok(())
}

// Check the OpenSSH text and wire format before installing a file. OpenSSH
// remains responsible for matching the key and checking the CA and validity.
pub(super) fn validate_certificate(text: &str) -> Result<()> {
    ensure!(
        text.len() <= MAX_KEY && text.lines().count() == 1,
        "Expected one SSH certificate up to 256 KiB"
    );
    let mut fields = text.split_whitespace();
    let kind = fields.next().context("Missing SSH certificate type")?;
    ensure!(
        kind.ends_with("-cert-v01@openssh.com")
            && ["ssh-", "ecdsa-", "sk-"]
                .iter()
                .any(|s| kind.starts_with(s)),
        "Expected an OpenSSH certificate"
    );
    let body = STANDARD
        .decode(fields.next().context("Missing SSH certificate data")?)
        .context("Invalid SSH certificate encoding")?;
    ensure!(
        body.starts_with(&(kind.len() as u32).to_be_bytes())
            && body[4..].starts_with(kind.as_bytes())
            && body.len() > 4 + kind.len(),
        "Invalid SSH certificate header"
    );
    Ok(())
}

fn read(path: &Path) -> Result<String> {
    ensure!(path.metadata()?.is_file(), "Expected a regular file");
    let mut text = Zeroizing::new(String::new());
    File::open(path)?
        .take(MAX_KEY as u64 + 1)
        .read_to_string(&mut text)?;
    ensure!(text.len() <= MAX_KEY, "Key exceeds 256 KiB");
    Ok(std::mem::take(&mut *text))
}

pub(super) fn resolve(raw: &str, home: &Path) -> Option<PathBuf> {
    let name = raw.trim().trim_matches('"');
    let path = name
        .strip_prefix("~/")
        .or_else(|| name.strip_prefix("~\\"))
        .map_or_else(|| PathBuf::from(name), |tail| home.join(tail));
    path.is_absolute().then_some(path)
}

fn missing(raw: Option<&str>, home: &Path) -> Result<bool> {
    let Some(raw) = raw else { return Ok(true) };
    let Some(path) = resolve(raw, home) else {
        return Ok(false);
    };
    Ok(!path.try_exists()? && !path.is_symlink())
}

fn adjacent_certificate(key: &Path) -> PathBuf {
    let mut name = key.as_os_str().to_owned();
    name.push("-cert.pub");
    name.into()
}

#[derive(PartialEq)]
pub(super) enum Repair {
    Key,
    Certificate,
}

pub(super) fn repair(
    local: &HostProfile,
    entry: &Entry,
    entries: &[Entry],
    home: &Path,
) -> Result<Option<Repair>> {
    if entry.identity.is_some() && missing(local.identity_file.as_deref(), home)? {
        return Ok(Some(Repair::Key));
    }
    let Some(incoming) = &entry.certificate else {
        return Ok(None);
    };
    if !missing(local.certificate_file.as_deref(), home)? {
        return Ok(None);
    }
    // Older restores installed just the private key. Only attach a certificate
    // automatically if the local key is identical and no other cert is in use.
    let Some(path) = local
        .identity_file
        .as_deref()
        .and_then(|s| resolve(s, home))
    else {
        return Ok(None);
    };
    let cert = adjacent_certificate(&path);
    if cert.is_symlink() || (cert.try_exists()? && read(&cert).as_ref().ok() != Some(incoming)) {
        return Ok(None);
    }
    let key = match &entry.identity {
        Some(Identity::Shared(i)) => entries[*i].identity.as_ref(),
        other => other.as_ref(),
    };
    let same = matches!(key, Some(Identity::Files { private, .. })
        if read(&path).map(Zeroizing::new).is_ok_and(|local| *local == *private));
    Ok(same.then_some(Repair::Certificate))
}

#[derive(Default)]
pub(super) struct Collector {
    seen: HashMap<PathBuf, usize>,
    size: usize,
    pub count: usize,
}

impl Collector {
    pub fn certificate(
        &mut self,
        key: Option<&Path>,
        explicit: Option<&str>,
        home: &Path,
    ) -> Result<Option<String>> {
        let path = match explicit {
            Some(s) if s.eq_ignore_ascii_case("none") => return Ok(None),
            Some(s) => resolve(s, home).context("Use an absolute or ~/ CertificateFile path")?,
            None => {
                let Some(key) = key else { return Ok(None) };
                let path = adjacent_certificate(key);
                if !path.try_exists()? {
                    return Ok(None);
                }
                path
            }
        };
        let text = Zeroizing::new(
            read(&path)
                .with_context(|| format!("Cannot read CertificateFile {}", path.display()))?,
        );
        validate_certificate(&text)
            .with_context(|| format!("Invalid CertificateFile {}", path.display()))?;
        self.size += text.len();
        ensure!(self.size <= LIMIT, "Backup exceeds 16 MiB");
        Ok(Some(text.to_string()))
    }

    pub fn load(&mut self, path: &Path, index: Option<usize>) -> Result<Identity> {
        let canonical = path
            .canonicalize()
            .with_context(|| format!("Cannot locate {}", path.display()))?;
        if let Some(&index) = self.seen.get(&canonical) {
            return Ok(Identity::Shared(index));
        }
        let mut private =
            Zeroizing::new(read(path).with_context(|| format!("Cannot read {}", path.display()))?);
        let mut pub_name = path.as_os_str().to_owned();
        pub_name.push(".pub");
        let pub_path = PathBuf::from(pub_name);
        let public = if pub_path.try_exists()? {
            Some(read(&pub_path).with_context(|| format!("Cannot read {}", pub_path.display()))?)
        } else {
            None
        };
        validate(&private, public.as_deref())
            .with_context(|| format!("Invalid key {}", path.display()))?;
        self.size += private.len() + public.as_ref().map_or(0, String::len);
        ensure!(self.size <= LIMIT, "Backup exceeds 16 MiB");
        if let Some(i) = index {
            self.seen.insert(canonical, i);
        }
        self.count += 1;
        Ok(Identity::Files {
            private: std::mem::take(&mut *private),
            public,
        })
    }

    pub fn collect(&mut self, entries: &mut [Entry], home: &Path) -> Result<()> {
        // Profiles saved before certificate support may have a separate manual
        // Host section, even if manual-file export is disabled.
        let config = home.join(".ssh/config");
        let mut certificates = HashMap::new();
        if entries
            .iter()
            .any(|entry| entry.host.certificate_file.is_none())
        {
            let text = super::migration::read(&config)
                .context("Cannot read SSH config for CertificateFile paths")?;
            for host in crate::ssh_config::parse_ssh_config_hosts(&text) {
                if let Some(cert) = host.certificate_file {
                    certificates.insert(host.alias.to_ascii_lowercase(), cert);
                }
            }
        }
        for (i, entry) in entries.iter_mut().enumerate() {
            let host = &mut entry.host;
            if host.certificate_file.is_none() {
                host.certificate_file = certificates.remove(&host.alias.to_ascii_lowercase());
            }
            let path = host
                .identity_file
                .as_deref()
                .filter(|s| !s.trim().eq_ignore_ascii_case("none"))
                .map(|raw| {
                    resolve(raw, home).with_context(|| {
                        format!("Use an absolute or ~/ key path for {}", host.alias)
                    })
                })
                .transpose()?;
            if let Some(key) = &path {
                entry.identity = Some(self.load(key, Some(i))?);
            }
            entry.certificate = self
                .certificate(path.as_deref(), host.certificate_file.as_deref(), home)
                .with_context(|| format!("Cannot export certificate for {}", host.alias))?;
        }
        Ok(())
    }
}

pub(super) fn private_dir(home: &Path) -> Result<tempfile::TempDir> {
    let ssh = home.join(".ssh");
    let mut builder = fs::DirBuilder::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder.recursive(true).create(&ssh)?;
    let dir = tempfile::Builder::new()
        .prefix("ssh-keeper-")
        .tempdir_in(ssh)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o700))?;
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        use std::process::Command;
        let system = PathBuf::from(std::env::var_os("SystemRoot").context("Missing SystemRoot")?)
            .join("System32");
        let user = Command::new(system.join("whoami.exe"))
            .args(["/user", "/fo", "csv", "/nh"])
            .creation_flags(0x08000000)
            .output()?;
        let text = String::from_utf8_lossy(&user.stdout);
        let sid = text
            .trim()
            .rsplit(',')
            .next()
            .unwrap_or("")
            .trim_matches('"');
        ensure!(
            user.status.success() && sid.starts_with("S-1-"),
            "Cannot determine Windows user"
        );
        let acl = Command::new(system.join("icacls.exe"))
            .arg(dir.path())
            .args(["/inheritance:r", "/grant:r", &format!("*{sid}:(OI)(CI)F")])
            .creation_flags(0x08000000)
            .output()?;
        ensure!(
            acl.status.success(),
            "Cannot restrict SSH key directory permissions"
        );
    }
    Ok(dir)
}

pub(super) fn write(path: &Path, contents: &str) -> Result<()> {
    let mut options = OpenOptions::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.write(true).create_new(true).open(path)?;
    file.write_all(contents.as_bytes())?;
    file.sync_all()?;
    Ok(())
}

// Keep the temporary directory only after config.json has been saved.
#[derive(Default)]
pub(super) struct Restore {
    dir: Option<tempfile::TempDir>,
    paths: HashMap<usize, String>,
    certificates: usize,
}

impl Restore {
    pub(super) fn restore(
        &mut self,
        entries: &[Entry],
        i: usize,
        home: &Path,
        host: &mut HostProfile,
        certificate_only: bool,
    ) -> Result<()> {
        if self.dir.is_none() {
            self.dir = Some(private_dir(home)?);
        }
        if !certificate_only && entries[i].identity.is_some() {
            host.identity_file = Some(self.restore_key(entries, i)?);
            host.certificate_file = entries[i].host.certificate_file.clone();
        }
        if let Some(cert) = &entries[i].certificate {
            let dir = self.dir.as_ref().unwrap().path();
            let name = format!("id_{i}-cert.pub");
            write(&dir.join(&name), cert)?;
            self.certificates += 1;
            host.certificate_file = Some(format!(
                "~/.ssh/{}/{name}",
                dir.file_name().unwrap().to_string_lossy()
            ));
        }
        Ok(())
    }

    fn restore_key(&mut self, entries: &[Entry], i: usize) -> Result<String> {
        let index = match &entries[i].identity {
            Some(Identity::Shared(index)) if *index < i => *index,
            Some(Identity::Files { .. }) => i,
            _ => anyhow::bail!("Invalid shared SSH key"),
        };
        if let Some(path) = self.paths.get(&index) {
            return Ok(path.clone());
        }
        let Some(Identity::Files { private, public }) = &entries[index].identity else {
            anyhow::bail!("Missing shared SSH key");
        };
        validate(private, public.as_deref())?;
        let dir = self.dir.as_ref().unwrap().path();
        // Never use a destination filename supplied by an archive.
        let name = format!("id_{index}");
        write(&dir.join(&name), private)?;
        if let Some(text) = public {
            write(&dir.join(format!("{name}.pub")), text)?;
        }
        let path = format!(
            "~/.ssh/{}/{name}",
            dir.file_name().unwrap().to_string_lossy()
        );
        self.paths.insert(index, path.clone());
        Ok(path)
    }

    pub(super) fn commit(self) -> (usize, usize) {
        if let Some(dir) = self.dir {
            let _ = dir.keep();
        }
        (self.paths.len(), self.certificates)
    }
}
