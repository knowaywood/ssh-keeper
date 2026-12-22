# SSH Keeper for Android

This standalone Android 11+ app uses Java, JSch and a bundled xterm.js terminal. It does not require Termux, a desktop connection or a remote web application. The phone has its own host list and credentials. It does not import desktop secrets.

## Connecting

1. Add a hostname or unbracketed IP, port and username. The display name is optional. Accounts on the same endpoint are stored separately.
2. Leave the password blank to type it at connection time. Entering one when editing a host requests system authentication and stores encrypted data using Android Keystore. Using or revealing a saved password requires a new biometric or screen-lock check.
3. Verify the first SHA-256 host fingerprint with the administrator before accepting it. A changed fingerprint blocks authentication. After independently confirming a rotation, remove the previous pin under **编辑 → 主机密钥指纹**. All users on that host and port share this pin.
4. Use the keyboard button and scrollable shortcut bar for shell input. Back backgrounds the session. Disconnect from the terminal or its notification. The foreground service sets the SSH heartbeat to 60 seconds by default. Set the interval to 0 to disable heartbeats. Network changes, process termination and device power management can interrupt a session.

This first build supports one interactive session, direct password authentication and ECDSA or RSA/SHA-2 server keys. Ed25519-only servers, private-key login, jump hosts and keyboard-interactive MFA are not supported. Host metadata and public key fingerprints are stored locally in app preferences. Only passwords are encrypted by the application.

## Build and test

On Linux, install JDK 17, Android SDK Platform 35, Build Tools 35.0.0, curl, zip, unzip and tar. Set ANDROID_HOME to the SDK directory. From the repository root run

```sh
apps/android/build.sh
python3 apps/android/tests/smoke.py
```

The script verifies the hashes of downloaded dependencies and writes a locally signed APK to `target/android/ssh-keeper-android.apk`. Keep `target/android/signing/local.p12` private and back it up before cleaning the build directory if you plan to update the same installation. This development key uses a fixed test password. To sign for distribution, set ANDROID_RELEASE_KEYSTORE to the absolute path of a separate protected keystore and supply ANDROID_RELEASE_PASSWORD through the environment.

The smoke test requires Paramiko and runs a temporary loopback SSH server against the Java connection class. It checks two users on the same port, terminal I/O and rejection before password authentication. It does not exercise Android APIs.

For device testing, verify login, initial trust and changed-key refusal, cancellation of system authentication, keyboard and rotation, and resumption after backgrounding. Test both notification and in-app disconnect. Confirm no credentials are carried over when changing usernames.
