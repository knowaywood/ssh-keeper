use super::{tests::setup, *};
use crate::ssh_config::{parse_ssh_config_hosts, render_managed_block};
use std::{fs, path::Path, process::Command};

#[test]
fn certificate_directive_round_trips_across_host_sections() {
    let hosts = parse_ssh_config_hosts(
        r#"
Host gateway other
    IdentityFile "~/.ssh/team key"
Host GATEWAY
    CertificateFile = "~/.ssh/team # 1.pub" # comment
Match user someone
    CertificateFile unwanted
Host *
    CertificateFile wildcard
"#,
    );
    assert_eq!(
        hosts[0].certificate_file.as_deref(),
        Some("~/.ssh/team # 1.pub")
    );
    assert_eq!(hosts.len(), 2);
    assert!(hosts[1].certificate_file.is_none());
    let config = render_managed_block(&hosts[..2], &Default::default());
    assert!(config.contains(r#"CertificateFile "~/.ssh/team # 1.pub""#));
    assert_eq!(
        parse_ssh_config_hosts(&config)[0].certificate_file,
        hosts[0].certificate_file
    );
}

#[test]
fn certificate_export_and_import_reject_missing_or_invalid_data() -> Result<()> {
    let temp = tempfile::tempdir()?;
    let (store, _) = setup(&temp);
    store.import_new_hosts("Host gateway\n CertificateFile ~/missing.pub\n")?;
    let mut entries = read_entries(&store)?;
    assert!(keys::Collector::default()
        .collect(&mut entries, temp.path())
        .is_err());
    assert!(!entries[0].has_files());
    let mut plain: serde_json::Value =
        serde_json::from_slice(&export_verified(&store, |_| Ok(()))?)?;
    plain["entries"][0]["certificate"] = "ssh-ed25519 not-a-certificate".into();
    assert!(decode(&plain.to_string(), "").is_err());
    for invalid in [
        "ssh-ed25519 AAAA",
        "ssh-ed25519-cert-v01@openssh.com AAAA",
        "-----BEGIN PRIVATE KEY-----\nsecret",
    ] {
        entries[0].certificate = Some(invalid.into());
        assert!(preview_entries(&store, &entries, temp.path()).is_err());
    }
    entries[0].certificate = None;
    entries[0].host.certificate_file = Some("x\nProxyCommand unexpected".into());
    assert!(preview_entries(&store, &entries, temp.path()).is_err());
    assert!(!temp.path().join(".ssh").exists());
    Ok(())
}

fn keygen(dir: &Path, args: &[&str]) -> Result<()> {
    let result = Command::new("ssh-keygen")
        .current_dir(dir)
        .arg("-q")
        .args(args)
        .output()?;
    ensure!(
        result.status.success(),
        "{}",
        String::from_utf8_lossy(&result.stderr)
    );
    Ok(())
}

#[test]
fn migrate_gateway_certificates_and_repair_legacy_keys() -> Result<()> {
    if let Err(e) = Command::new("ssh-keygen").arg("-?").output() {
        if e.kind() == std::io::ErrorKind::NotFound {
            return Ok(());
        }
        return Err(e.into());
    }
    let src = tempfile::tempdir()?;
    let dst = tempfile::tempdir()?;
    let (source, _) = setup(&src);
    let (target, _) = setup(&dst);
    let ssh = src.path().join(".ssh");
    fs::create_dir(&ssh)?;
    for name in ["test_ca", "id_ed25519"] {
        keygen(&ssh, &["-t", "ed25519", "-N", "", "-f", name])?;
    }
    // The same private key has a custom gateway certificate and a different
    // automatically discovered certificate for another alias and default use.
    for principal in ["gateway", "other"] {
        let names = principal.to_owned();
        #[cfg(target_os = "linux")]
        let names = if principal == "gateway" {
            format!(
                "{principal},{}",
                String::from_utf8(Command::new("id").arg("-un").output()?.stdout)?.trim()
            )
        } else {
            names
        };
        keygen(
            &ssh,
            &[
                "-s",
                "test_ca",
                "-I",
                principal,
                "-n",
                &names,
                "id_ed25519.pub",
            ],
        )?;
        if principal == "gateway" {
            fs::rename(
                ssh.join("id_ed25519-cert.pub"),
                ssh.join("custom # cert.pub"),
            )?;
        }
    }
    let gateway = fs::read_to_string(ssh.join("custom # cert.pub"))?;
    let other = fs::read_to_string(ssh.join("id_ed25519-cert.pub"))?;
    let hosts = "Host gateway\n HostName gateway.test\n User tunnel\n IdentityFile ~/.ssh/id_ed25519\nHost other\n User dev\n IdentityFile ~/.ssh/id_ed25519\nHost target\n ProxyJump gateway\n";
    source.import_new_hosts(hosts)?;
    // Pre-upgrade profiles don't know about the manual certificate directive.
    fs::write(
        ssh.join("config"),
        format!("{hosts}Host gateway\n CertificateFile \"~/.ssh/custom # cert.pub\"\n"),
    )?;
    let options = ExportOptions {
        keys: true,
        defaults: true,
        ..Default::default()
    };
    let archive = migration_verified(&source, src.path(), &options, |_| Ok(()))?;
    assert_eq!(archive.key_count, 1);
    let encrypted = std::str::from_utf8(&archive.data)?;
    assert!(!encrypted.contains("ssh-ed25519-cert"));
    let mut entries = decode(encrypted, &archive.recovery_code)?;
    assert_eq!(entries[0].certificate.as_deref(), Some(gateway.as_str()));
    assert_eq!(entries[1].certificate.as_deref(), Some(other.as_str()));
    assert!(!entries[2].has_files());
    entries[0].host.certificate_file = Some(r"C:\Users\old\.ssh\custom.pub".into());
    let local = dst.path().join(".ssh");
    fs::create_dir(&local)?;
    let path = local.join("config");
    let stale = "Host gateway\n    CertificateFile ~/.ssh/old-missing-cert.pub\n";
    fs::write(&path, stale)?;
    let preview = preview_entries(&target, &entries, dst.path())?;
    assert_eq!(preview.defaults, ["id_ed25519"]);
    assert_eq!(preview.certificates, ["gateway", "other"]);
    apply(
        &target,
        entries,
        dst.path(),
        &ImportOptions {
            defaults: true,
            ..Default::default()
        },
        Some(&preview),
    )?;
    let state = target.load()?;
    assert_eq!(state.hosts[0].identity_file, state.hosts[1].identity_file);
    for (host, expected) in state.hosts.iter().zip([&gateway, &other]) {
        let cert = host.certificate_file.as_deref().unwrap();
        assert!(cert.starts_with("~/.ssh/ssh-keeper-") && cert.ends_with("-cert.pub"));
        let file = keys::resolve(cert, dst.path()).unwrap();
        assert_eq!(&fs::read_to_string(&file)?, expected);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(fs::metadata(&file)?.permissions().mode() & 0o777, 0o600);
        }
    }
    assert_eq!(
        fs::read_to_string(local.join("id_ed25519-cert.pub"))?,
        other
    );
    assert_eq!(state.hosts[2].proxy_jump.as_deref(), Some("gateway"));
    target.sync_hosts(&path)?;
    let config = fs::read_to_string(&path)?;
    assert!(config.starts_with(stale));
    assert!(!config.contains("Users") && !config.contains("custom # cert.pub"));
    let cert_path = state.hosts[0].certificate_file.as_deref().unwrap();
    assert!(config.contains(&format!("CertificateFile {cert_path}")));
    let parsed = parse_ssh_config_hosts(&config);
    assert_eq!(parsed[0].user, "tunnel");
    assert_eq!(parsed[0].certificate_file.as_deref(), Some(cert_path));
    #[cfg(target_os = "linux")]
    {
        let effective = Command::new("ssh")
            .args(["-G", "-F"])
            .arg(&path)
            .arg("gateway")
            .output()?;
        assert!(effective.status.success());
        assert!(String::from_utf8(effective.stdout)?
            .lines()
            .any(|l| l == format!("certificatefile {cert_path}")));
        if std::env::var_os("KEEPER_TEST_SSHD").is_some() {
            authenticate(&ssh, dst.path(), &config)?;
        }
    }

    // Re-import repairs a missing certificate only for a byte-identical key.
    let old = tempfile::tempdir()?;
    let (legacy, _) = setup(&old);
    let old_ssh = old.path().join(".ssh");
    fs::create_dir(&old_ssh)?;
    fs::copy(ssh.join("id_ed25519"), old_ssh.join("id_ed25519"))?;
    fs::write(old_ssh.join("different"), "local key")?;
    legacy.import_new_hosts(&hosts.replace(
        "User dev\n IdentityFile ~/.ssh/id_ed25519",
        "User dev\n IdentityFile ~/.ssh/different",
    ))?;
    let entries = decode(encrypted, &archive.recovery_code)?;
    let plan = preview_entries(&legacy, &entries, old.path())?;
    assert_eq!(plan.repairs, ["gateway"]);
    assert_eq!(plan.existing_keys, ["other"]);
    apply(
        &legacy,
        entries,
        old.path(),
        &Default::default(),
        Some(&plan),
    )?;
    let repaired = legacy.find_host_by_alias("gateway")?.unwrap();
    assert_eq!(repaired.identity_file.as_deref(), Some("~/.ssh/id_ed25519"));
    let file = keys::resolve(repaired.certificate_file.as_deref().unwrap(), old.path()).unwrap();
    assert_eq!(fs::read_to_string(file)?, gateway);
    let entries = decode(encrypted, &archive.recovery_code)?;
    assert!(preview_entries(&legacy, &entries, old.path())?
        .repairs
        .is_empty());
    assert_eq!(
        legacy
            .find_host_by_alias("other")?
            .unwrap()
            .identity_file
            .as_deref(),
        Some("~/.ssh/different")
    );
    let collision = tempfile::tempdir()?;
    fs::write(
        collision.path().join("id_ed25519-cert.pub"),
        "local certificate",
    )?;
    assert!(!migration::default_available(
        collision.path(),
        "id_ed25519"
    )?);
    Ok(())
}

// Optional Linux integration check. A single-use sshd reads from stdin and
// trusts only the temporary CA. No network listener or user config is used.
#[cfg(target_os = "linux")]
fn authenticate(ssh: &Path, home: &Path, config: &str) -> Result<()> {
    keygen(ssh, &["-t", "ed25519", "-N", "", "-f", "server"])?;
    let user = String::from_utf8(Command::new("id").arg("-un").output()?.stdout)?;
    fs::write(ssh.join("sshd_config"), format!("HostKey {0}/server\nTrustedUserCAKeys {0}/test_ca.pub\nAuthorizedKeysFile none\nPasswordAuthentication no\nKbdInteractiveAuthentication no\nMaxAuthTries 1\n", ssh.display()))?;
    fs::write(
        ssh.join("known_hosts"),
        format!(
            "gateway.test {}",
            fs::read_to_string(ssh.join("server.pub"))?
        ),
    )?;
    fs::write(
        ssh.join("client"),
        config.replace("~/", &format!("{}/", home.display())),
    )?;
    let result = Command::new("ssh")
        .current_dir(ssh)
        .args([
            "-v",
            "-F",
            "client",
            "-l",
            user.trim(),
            "-oBatchMode=yes",
            "-oIdentitiesOnly=yes",
            "-oIdentityAgent=none",
            "-oStrictHostKeyChecking=yes",
            "-oUserKnownHostsFile=known_hosts",
            "-oProxyCommand=/usr/sbin/sshd -i -e -f sshd_config",
            "gateway",
            "true",
        ])
        .output()?;
    let log = String::from_utf8_lossy(&result.stderr);
    ensure!(
        result.status.success()
            && log
                .lines()
                .any(|l| l.contains("Server accepts key") && l.contains("ED25519-CERT")),
        "{log}"
    );
    Ok(())
}
