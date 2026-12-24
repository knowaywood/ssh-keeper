# SSH Keeper for Android

The Android 11+ app runs a bundled React dashboard in Tauri 2. It works independently of Termux, a desktop or a remote web application. The APK includes ARM64 and x86-64 libraries.

## Shared code and Android integration

- The desktop and mobile apps share the host list, search and styles in `packages/ui`, data types in `packages/types` and Tauri calls in `packages/api`. The desktop frontend supplies the Vite toolchain. Each platform supplies its own actions and layout.
- Both Rust backends use `ssh-keeper-core` for host profiles, credential keys, credential status, effective keepalive display and TCP checks. Android builds the core with desktop storage, launcher and OS integrations disabled.
- `KeeperPlugin.kt` connects the Android Rust backend to `MainActivity`. The dashboard receives public host fields and session identifiers. The Android side handles forms, keys, passwords, system authentication, the file picker, config import and export, JSch SSH and SFTP, and foreground sessions. A separate WebView runs the bundled xterm.js terminal.
- An upgrade signed by the same key keeps the app ID, preferences, account keys and Keystore alias used in 0.1.6. Each phone has its own host list and credentials. Use Backup to transfer saved passwords and host profiles, or SSH Config for plain OpenSSH files.

## Connecting

1. Add a hostname or unbracketed IP, port and username. The display name is optional. Accounts on the same endpoint are stored separately.
2. Leave the password blank to type it at connection time. Entering one when editing a host requests system authentication and stores encrypted data using Android Keystore. Using or revealing a saved password requires a new biometric or screen-lock check.
3. Verify the first SHA-256 host fingerprint with the administrator before accepting it. A changed fingerprint blocks authentication. After independently confirming a rotation, remove the previous pin under **Edit Host → Host key fingerprint**. All users on that host and port share this pin.
4. Use the keyboard button and scrollable shortcut bar for shell input. Back or **Hosts** returns to the host list while keeping the shell connected. Select a running session to resume it, or open another connection. **Disconnect** closes only the displayed session. The notification action closes all sessions. The service buffers up to 128 KiB of recent terminal output per session. The foreground service sets the SSH heartbeat to 60 seconds by default. Set the interval to 0 to disable heartbeats. Network changes, process termination and device power management can interrupt a session.

## Host management

Search by display name, hostname, user, port or note. **TCP Test** checks port reachability without logging in. **Keepalive** controls the global heartbeat and missed reply limit. Blank per-host fields inherit those values. Existing 0.1.6 profiles keep their explicit interval until you clear it. Turning off global keepalive overrides all intervals.

**SSH Config** opens the Android file picker. Import supports simple, explicit OpenSSH Host blocks with User, HostName, Port, ServerAliveInterval and ServerAliveCountMax, plus a single ProxyJump referencing a direct Host alias. Check the preview before confirming. Duplicate accounts, wildcard entries, ProxyCommand and unresolved jumps are skipped. Include and Match files must be expanded first. This is a subset parser, so use standalone entries with explicit parameters. Files are limited to 1 MiB and 500 new accounts per import. Export creates a separate OpenSSH file with effective keepalive values and safe, unique aliases. It excludes passwords, private keys, notes and fingerprints.

For an unsaved password, check **Save password after successful login** to authenticate with Android and stage an encrypted copy. The app stores it after the password login opens a shell. A rejected saved password pauses autofill for that account. Reconnect and check **Replace password and resume autofill after login** to replace it on success.

## Encrypted backup

Choose **Backup → Import** to open a desktop `.sshk.json` file directly. Anyone with that file can read its SSH passwords. Delete the file after transfer.

For encrypted backups, choose **Backup → Export** on Android. Use a unique passphrase of at least 12 characters and store it separately. Transfer the encrypted `.sshk` file (up to 16 MiB) privately. On the other device, choose **Backup → Import** or **Import Backup** and enter the same passphrase.

Android asks for a biometric or device credential check for each password that it reads or saves. Exports without passwords also require verification. Canceling verification discards staged changes. Review the account list before confirming. Only use backups you trust.

Android keeps existing profiles and passwords. A matching account can receive a missing password. Android groups aliases by username, hostname and port, so additional aliases for the same account are skipped. Only single-hop routes through an explicit direct alias are supported. Unresolved routes are skipped. Review the jump host and keepalive interval on the destination. Android ignores key files embedded in encrypted desktop backups. Android exports exclude private keys, host fingerprints and global settings. Desktop key and working directory paths are retained as metadata.

## Authentication and routing

- **Key** opens the system file picker for one login. Choose a private key up to 256 KiB and enter its passphrase if encrypted. The app does not persist private keys or passphrases. Tests cover encrypted RSA PEM and OpenSSH Ed25519 keys.
- **Edit Host → Jump host** uses one direct account with a saved password. Configure the gateway first, including after importing a config. The app verifies the gateway and target fingerprints separately and opens the target connection through an SSH forwarding channel. Check the endpoint before approving each fingerprint. A missing or unusable gateway stops the connection.
- Server host keys can use ECDSA, RSA/SHA-2 or Ed25519. Keyboard-interactive MFA, agent forwarding and multi-hop chains are unsupported. The phone stores host metadata and public key fingerprints locally in preferences. Only saved passwords are encrypted by the application.

## Files and preferences

**Files** opens SFTP on the current authenticated session. Tap a directory to browse or a file to download using Android's file picker. **Upload** prompts for a local document and destination filename. Upload checks for an existing name and stages a temporary file before renaming. Symlinks and special files are hidden. The server must enable the SFTP subsystem.

**Settings** offers dark, light or system appearance, four terminal font sizes and an on-demand GitHub release check. The terminal keeps its dark palette. When a newer stable version with an APK is available, the release link opens in a browser for manual installation.

## Build and test

On Linux x86-64, install Rust with rustup, Node.js 22 with npm, JDK 17, Gradle 8.14.3, Android SDK Platform 36, Build Tools 35.0.0, NDK 27.2.12479018, curl, unzip and tar. Set `ANDROID_HOME` to the SDK directory. The default NDK path is `$ANDROID_HOME/ndk/27.2.12479018`. Set `NDK_HOME` to override it. Run the following from the repository root.

```sh
rustup target add aarch64-linux-android x86_64-linux-android
npm --prefix apps/desktop ci
npm --prefix apps/desktop run build
apps/android/build.sh
apps/android/tests/dashboard.sh
python3 apps/android/tests/smoke.py
javac -d target/android apps/android/src/SshConfig.java apps/android/tests/TestConfig.java
java -ea -cp target/android io.sshkeeper.mobile.TestConfig
apps/android/tests/backup.sh
apps/android/tests/terminal.sh
```

For a separate test installation, run `apps/android/build.sh -PkeeperPreview`. The preview APK at `target/android/ssh-keeper-preview.apk` uses `io.sshkeeper.mobile.preview` and has its own storage. A normal update needs the original signing key. Keep the old installation if the signatures differ, since uninstalling it removes local credentials.

The build script verifies the downloaded JSch, Bouncy Castle and xterm archives, compiles the frontend and both Rust targets, assembles the app with Gradle and writes a locally signed APK to `target/android/ssh-keeper-android.apk`. Keep `target/android/signing/local.p12` private and back it up before cleaning the build directory if you plan to update the same installation. This development key uses a fixed test password. To sign for distribution, set ANDROID_RELEASE_KEYSTORE to the absolute path of a separate protected keystore and supply ANDROID_RELEASE_PASSWORD through the environment.

The smoke test requires Paramiko and runs a temporary loopback SSH server against the Java connection class. It also requires ssh-keygen. It checks two users on the same port, terminal I/O, authentication errors, concurrent sessions, jump routing, key authentication and SFTP transfers.

The dashboard test runs the desktop preview and the mobile React bundle with simulated Tauri responses in Chrome. The backup test runs the native UI tests and exchanges an encrypted test file with the desktop Rust core in both directions. The native UI tests require Maven, JDK 17 and Paramiko. They use Robolectric with Android 15, a stand-in for TauriActivity and a temporary local SSH server. The terminal test runs the packaged HTML and JavaScript in headless Chrome. Set CHROME to override the google-chrome executable. These tests do not replace on-device validation of biometrics, system file providers, WebView input methods or background restrictions.

For device testing, verify login, initial trust and changed-key refusal, cancellation of system authentication, keyboard and rotation, and resumption after backgrounding. Test both notification and in-app disconnect. Confirm no credentials are carried over when changing usernames.
