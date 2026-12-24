#![cfg(unix)]
use ssh_keeper_core::{
    auth::AuthGate, ssh_config::parse_ssh_config_hosts, ConfigStore, PasswordVault,
    VaultBackendMode,
};
use std::{fs, os::unix::fs::PermissionsExt, process::Command};
const KEY: &str = "alice@target.test:2222";
fn setup() -> (tempfile::TempDir, ConfigStore, PasswordVault) {
    let dir = tempfile::tempdir().unwrap();
    let store = ConfigStore::with_dir(dir.path());
    store
        .update_settings(|s| {
            s.vault_backend = VaultBackendMode::EncryptedFile;
            s.system_ssh_path = Some(dir.path().join("mock").display().to_string());
        })
        .unwrap();
    for profile in parse_ssh_config_hosts("Host target second\n HostName target.test\n User alice\n Port 2222\nHost jump\n HostName jump.test\n User bob\n") {
        store.upsert_host(profile).unwrap();
    }
    let vault = PasswordVault::new(store.clone(), VaultBackendMode::EncryptedFile);
    vault.set_password(KEY, "saved-test").unwrap();
    (dir, store, vault)
}
fn run(store: &ConfigStore, script: &str, args: &[&str], status: i32) {
    let dir = store.config_dir();
    for (name, body) in [
        ("mock", script),
        (
            "zenity",
            r#"echo confirmation >> confirmations
test -f accept"#,
        ),
        (
            "ui",
            r#"echo hit >> hits
case "$1" in
  new@fresh.test*) if [ "$(wc -l < hits)" -eq 1 ]; then echo first-input; else echo corrected-input; fi; exit 0;;
  alice@target.test*) test -f retry || exit 1; echo replacement; exit 0;;
  *password*) exit 1;;
esac
echo manual"#,
        ),
    ] {
        let path = dir.join(name);
        fs::write(&path, format!("#!/bin/sh\nset -e\n{body}\n")).unwrap();
        fs::set_permissions(path, fs::Permissions::from_mode(0o700)).unwrap();
    }
    let out = Command::new(env!("CARGO_BIN_EXE_ssh-keeper-wrap"))
        .current_dir(dir)
        .env("SSH_KEEPER_CONFIG_DIR", dir)
        .env("PATH", format!("{}:/usr/bin:/bin", dir.display()))
        .env("DISPLAY", ":99")
        .env("SSH_ASKPASS", dir.join("ui"))
        .env_remove("SSH_ASKPASS_PROMPT")
        .args(args)
        .output()
        .unwrap();
    assert_eq!(out.status.code(), Some(status), "{out:?}");
    assert!(out.stdout.is_empty());
    assert!(!String::from_utf8_lossy(&out.stderr).contains("saved-test"));
}

#[test]
fn repeat_pauses_and_cancel_silences_reconnect_without_overwrite() {
    let (dir, store, vault) = setup();
    run(
        &store,
        r#"p="alice@target.test's password:"
test "$("$SSH_ASKPASS" "$p")" = saved-test
if "$SSH_ASKPASS" "$p"; then exit 9; fi
if "$SSH_ASKPASS" "$p"; then exit 8; fi"#,
        &["target"],
        0,
    );
    assert!(AuthGate::paused(&store, KEY).unwrap());
    run(
        &store,
        r#""$SSH_ASKPASS" "alice@target.test's password:""#,
        &["second"],
        1,
    );
    assert_eq!(
        fs::read_to_string(dir.path().join("hits")).unwrap(),
        "hit\n"
    );
    assert_eq!(
        vault.get_password(KEY).unwrap().as_deref(),
        Some("saved-test")
    );
    vault.set_password(KEY, "replacement").unwrap();
    run(
        &store,
        r#"test "$("$SSH_ASKPASS" "alice@target.test's password:")" = replacement"#,
        &["second"],
        0,
    );
}

#[test]
fn only_matching_denial_pauses() {
    for (message, paused) in [
        ("Connection timed out", false),
        ("alice@target.test: Permission denied (publickey).", false),
        (
            "alice@target.test: Permission denied (publickey,password).",
            true,
        ),
    ] {
        let (_dir, store, _vault) = setup();
        run(
            &store,
            &format!(
                r#"test "$("$SSH_ASKPASS" "alice@target.test's password:")" = saved-test
echo '{message}' >&2
exit 255"#
            ),
            &["target"],
            255,
        );
        assert_eq!(AuthGate::paused(&store, KEY).unwrap(), paused);
    }
}
#[test]
fn jump_and_otp_are_separate() {
    let (_dir, store, vault) = setup();
    vault.set_password("bob@jump.test:22", "jump-test").unwrap();
    run(
        &store,
        r#"test "$("$SSH_ASKPASS" "bob@jump.test's password:")" = jump-test
test "$("$SSH_ASKPASS" "OTP:")" = manual
test "$("$SSH_ASKPASS" "alice@target.test's password:")" = saved-test"#,
        &["-J", "jump", "target"],
        0,
    );
}
#[test]
fn shared_credentials_and_explicit_overrides() {
    let (_dir, store, vault) = setup();
    assert!(store
        .find_host_by_target("target", Some("bob"), None)
        .unwrap()
        .is_none());
    assert!(store
        .find_host_by_target("target", None, Some(22))
        .unwrap()
        .is_none());
    assert!(store
        .find_host_by_target("target.test", None, None)
        .unwrap()
        .is_none());
    store.remove_host("target").unwrap();
    assert!(vault.get_password(KEY).unwrap().is_some());
    store.remove_host("second").unwrap();
    assert!(vault.get_password(KEY).unwrap().is_none());
}

#[test]
fn independent_connections_can_follow_immediately() {
    let (_dir, store, _vault) = setup();
    for alias in ["target", "second"] {
        run(
            &store,
            r#"test "$("$SSH_ASKPASS" "alice@target.test's password:")" = saved-test"#,
            &[alias],
            0,
        );
    }
}

#[test]
fn failed_vault_delete_keeps_host_and_encrypted_data() {
    let (_dir, store, _vault) = setup();
    store.remove_host("second").unwrap();
    let original = fs::read(store.vault_file_path()).unwrap();
    fs::write(store.vault_key_path(), "bad key").unwrap();
    assert!(store.remove_host("target").is_err());
    assert!(store.find_host_by_alias("target").unwrap().is_some());
    assert_eq!(fs::read(store.vault_file_path()).unwrap(), original);
}

const FRESH: &str = "new@fresh.test:2202";
const SUCCESS: &str = r#"Authenticated to fresh.test ([192.0.2.2]:2202) using "password"."#;

#[test]
fn record_only_last_response_after_direct_password_authentication() {
    let (_dir, store, vault) = setup();
    run(
        &store,
        &format!(
            r#"p="new@fresh.test's password:"
test "$("$SSH_ASKPASS" "$p")" = first-input
test "$("$SSH_ASKPASS" "$p")" = corrected-input
if grep -q 'corrected-input' "$SSH_KEEPER_STATE_FILE"; then exit 8; fi
echo '{SUCCESS}' >&2
exit 7"#
        ),
        &["-p", "2202", "new@fresh.test"],
        7,
    );
    assert_eq!(
        store
            .find_host_by_alias("fresh.test")
            .unwrap()
            .unwrap()
            .credential_key(),
        FRESH
    );
    assert!(verified(&store, FRESH));
    assert_eq!(
        vault.get_password(FRESH).unwrap().as_deref(),
        Some("corrected-input")
    );
    run(
        &store,
        r#"test "$("$SSH_ASKPASS" "new@fresh.test's password:")" = corrected-input"#,
        &["fresh.test"],
        0,
    );
}

#[test]
fn ambiguous_or_disabled_recording_never_persists() {
    for (line, enabled, jump) in [
        ("".into(), true, false),
        (
            SUCCESS.replace("password", "publickey") + "\n" + SUCCESS,
            true,
            false,
        ),
        (SUCCESS.replace("fresh.test", "other.test"), true, false),
        (SUCCESS.replace("2202", "22"), true, false),
        (SUCCESS.into(), false, false),
        (SUCCESS.into(), true, true),
        (
            "new@fresh.test: Permission denied (password).".into(),
            true,
            false,
        ),
    ] {
        let (_dir, store, vault) = setup();
        store
            .update_settings(|s| s.auto_record_passwords = enabled)
            .unwrap();
        let mut args = vec!["-p", "2202", "new@fresh.test"];
        if jump {
            args.splice(0..0, ["-J", "jump"]);
        }
        run(
            &store,
            &format!(
                r#"test "$("$SSH_ASKPASS" "new@fresh.test's password:")" = first-input
echo '{line}' >&2"#
            ),
            &args,
            0,
        );
        assert!(store.find_host_by_alias("fresh.test").unwrap().is_none());
        assert!(vault.get_password(FRESH).unwrap().is_none());
    }
}

#[test]
fn first_login_never_replaces_a_manual_save() {
    let (_dir, store, vault) = setup();
    let host = store.find_host_by_alias("target").unwrap().unwrap();
    store.record_first_login(host, "new-input").unwrap();
    assert_eq!(
        vault.get_password(KEY).unwrap().as_deref(),
        Some("saved-test")
    );
}

#[cfg(target_os = "linux")]
#[test]
fn update_after_success_requires_explicit_confirmation() {
    for (accept, method) in [(true, "password"), (false, "password"), (true, "publickey")] {
        let (dir, store, vault) = setup();
        fs::write(dir.path().join("retry"), "").unwrap();
        if accept {
            fs::write(dir.path().join("accept"), "").unwrap();
        }
        run(
            &store,
            &format!(
                r#"p="alice@target.test's password:"
test "$("$SSH_ASKPASS" "$p")" = saved-test
test "$("$SSH_ASKPASS" "$p")" = replacement
printf 'Authenticated to target.test ([2001:db8::1]:2222) using "{method}".\r\n' >&2"#
            ),
            &["target"],
            0,
        );
        let updated = accept && method == "password";
        assert_eq!(verified(&store, KEY), updated);
        assert_eq!(
            vault.get_password(KEY).unwrap().unwrap(),
            if updated { "replacement" } else { "saved-test" }
        );
        assert_eq!(AuthGate::paused(&store, KEY).unwrap(), !updated);
        assert_eq!(
            dir.path().join("confirmations").exists(),
            method == "password"
        );
    }
}

#[test]
fn second_window_does_not_submit_while_first_is_authenticating() {
    let (dir, store, _vault) = setup();
    let wrapper = env!("CARGO_BIN_EXE_ssh-keeper-wrap");
    let script = format!(
        r#"p="alice@target.test's password:"
if [ -f running ]; then
    if "$SSH_ASKPASS" "$p"; then exit 9; fi
else
    test "$("$SSH_ASKPASS" "$p")" = saved-test
    touch running
    env -u SSH_KEEPER_ASKPASS_MODE -u SSH_ASKPASS "{wrapper}" second
    echo 'alice@target.test: Permission denied (password).' >&2
    exit 255
fi"#
    );
    run(&store, &script, &["target"], 255);
    assert!(!dir.path().join("hits").exists());
    assert!(AuthGate::paused(&store, KEY).unwrap());
}

#[test]
fn stale_confirmation_cannot_overwrite_manual_changes() {
    let (_dir, store, vault) = setup();
    let mut gate = AuthGate::acquire(&store, KEY).unwrap();
    let revision = gate.revision();
    gate.reject(revision).unwrap();
    drop(gate);
    vault.set_password(KEY, "edited").unwrap();
    assert!(store
        .update_after_confirmation(KEY, "stale", revision, VaultBackendMode::EncryptedFile)
        .is_err());
    assert_eq!(vault.get_password(KEY).unwrap().unwrap(), "edited");
}

#[test]
fn rejected_correction_suppresses_more_attempts() {
    let (dir, store, vault) = setup();
    fs::write(dir.path().join("retry"), "").unwrap();
    run(
        &store,
        r#"p="alice@target.test's password:"
test "$("$SSH_ASKPASS" "$p")" = saved-test
test "$("$SSH_ASKPASS" "$p")" = replacement
if "$SSH_ASKPASS" "$p"; then exit 9; fi
echo 'alice@target.test: Permission denied (password).' >&2
exit 255"#,
        &["target"],
        255,
    );
    run(
        &store,
        r#""$SSH_ASKPASS" "alice@target.test's password:""#,
        &["second"],
        1,
    );
    assert_eq!(
        fs::read_to_string(dir.path().join("hits")).unwrap(),
        "hit\n"
    );
    assert_eq!(vault.get_password(KEY).unwrap().unwrap(), "saved-test");
}

#[test]
fn remote_exit_255_after_success_is_not_a_password_failure() {
    let (_dir, store, _vault) = setup();
    run(
        &store,
        r#"test "$("$SSH_ASKPASS" "alice@target.test's password:")" = saved-test
echo 'Authenticated to target.test ([192.0.2.2]:2222) using "password".' >&2
echo 'alice@target.test: Permission denied (password).' >&2
exit 255"#,
        &["target"],
        255,
    );
    assert!(!AuthGate::paused(&store, KEY).unwrap());
    assert!(verified(&store, KEY));
}

#[test]
fn same_ip_second_account_is_recorded_and_reused_without_changing_default() {
    let (_dir, store, vault) = setup();
    for profile in
        parse_ssh_config_hosts("Host fresh.test\n HostName fresh.test\n User alice\n Port 2202\n")
    {
        store.upsert_host(profile).unwrap();
    }
    let original = "alice@fresh.test:2202";
    vault.set_password(original, "alice-saved").unwrap();
    run(
        &store,
        &format!(
            r#"test "$("$SSH_ASKPASS" "new@fresh.test's password:")" = first-input
echo '{SUCCESS}' >&2"#
        ),
        &["new@fresh.test"],
        0,
    );
    assert_eq!(
        vault.get_password(FRESH).unwrap().as_deref(),
        Some("first-input")
    );
    let second = store
        .find_host_by_target("fresh.test", Some("new"), None)
        .unwrap()
        .unwrap();
    assert_ne!(second.alias, "fresh.test");
    for args in [
        vec!["new@fresh.test"],
        vec!["-l", "new", "fresh.test"],
        vec![second.alias.as_str()],
    ] {
        run(
            &store,
            r#"test "$("$SSH_ASKPASS" "new@fresh.test's password:")" = first-input"#,
            &args,
            0,
        );
    }
    run(
        &store,
        r#"test "$("$SSH_ASKPASS" "alice@fresh.test's password:")" = alice-saved"#,
        &["fresh.test"],
        0,
    );
}

#[test]
fn explicit_user_respects_alias_endpoint_and_port() {
    let (_dir, store, vault) = setup();
    for profile in parse_ssh_config_hosts("Host 192.0.2.1\n HostName 192.0.2.1\n User alice\nHost work\n HostName 192.0.2.1\n User bob\nHost alternate\n HostName 192.0.2.1\n User bob\n Port 2222\n") {
        store.upsert_host(profile).unwrap();
    }
    vault.set_password("bob@192.0.2.1:22", "bob-saved").unwrap();
    run(
        &store,
        r#"test "$("$SSH_ASKPASS" "bob@192.0.2.1's password:")" = bob-saved"#,
        &["bob@192.0.2.1"],
        0,
    );
    assert!(store
        .find_host_by_target("192.0.2.1", Some("Bob"), None)
        .unwrap()
        .is_none());
    assert!(store
        .find_host_by_target("192.0.2.1", Some("bob"), Some(2223))
        .unwrap()
        .is_none());
    assert!(store
        .find_host_by_target("alternate", Some("alice"), None)
        .unwrap()
        .is_none());
}

fn verified(store: &ConfigStore, key: &str) -> bool {
    AuthGate::saved_status(store, key, VaultBackendMode::EncryptedFile).unwrap()
        == ssh_keeper_core::CredentialStatus::Verified
}

#[test]
fn only_a_matching_password_result_verifies_the_saved_revision() {
    for (line, expected) in [
        (
            r#"Authenticated to target.test ([192.0.2.2]:2222) using "password"."#,
            true,
        ),
        (
            r#"Authenticated to target.test ([192.0.2.2]:22) using "password"."#,
            false,
        ),
        (
            r#"Authenticated to other.test ([192.0.2.2]:2222) using "password"."#,
            false,
        ),
        (
            r#"Authenticated to target.test ([192.0.2.2]:2222) using "publickey"."#,
            false,
        ),
        (
            r#"Authenticated using "password" with partial success.
Authenticated to target.test ([192.0.2.2]:2222) using "password"."#,
            false,
        ),
        ("", false),
    ] {
        let (_dir, store, vault) = setup();
        store
            .update_settings(|s| s.auto_record_passwords = false)
            .unwrap();
        assert!(!verified(&store, KEY));
        run(
            &store,
            &format!(
                r#"test "$("$SSH_ASKPASS" "alice@target.test's password:")" = saved-test
echo '{line}' >&2"#
            ),
            &["target"],
            0,
        );
        assert_eq!(verified(&store, KEY), expected, "{line}");
        vault.set_password(KEY, "changed").unwrap();
        assert!(!verified(&store, KEY));
    }
}

#[test]
fn proxy_login_requires_target_autofill_and_target_password_success() {
    for (target, method, expected) in [
        (false, "password", false),
        (true, "publickey", false),
        (true, "password", true),
    ] {
        let (_dir, store, vault) = setup();
        vault.set_password("bob@jump.test:22", "jump-test").unwrap();
        let prompt = if target {
            r#"test "$("$SSH_ASKPASS" "alice@target.test's password:")" = saved-test"#
        } else {
            ":"
        };
        run(
            &store,
            &format!(
                r#"test "$("$SSH_ASKPASS" "bob@jump.test's password:")" = jump-test
echo 'Authenticated to jump.test ([192.0.2.1]:22) using "password".' >&2
{prompt}
echo 'Authenticated to target.test (via proxy) using "{method}".' >&2"#
            ),
            &["-J", "jump", "target"],
            0,
        );
        assert_eq!(verified(&store, KEY), expected);
        assert!(!verified(&store, "bob@jump.test:22"));
    }
}
