# SSH Keeper for Android

The Android 11+ app runs a bundled React dashboard in Tauri 2. It works independently of Termux, a desktop or a remote web application. The APK includes ARM64 and x86-64 libraries.

## Shared code and Android integration

- The desktop and mobile apps share base styles in `packages/ui`, data types in `packages/types` and Tauri calls in `packages/api`. The desktop frontend supplies the Vite toolchain. Each platform supplies its own actions and layout.
- Both Rust backends use `ssh-keeper-core` for host profiles, credential keys, credential status, effective keepalive display and TCP checks. Android builds the core with desktop storage, launcher and OS integrations disabled.
- `KeeperPlugin.kt` connects the Android Rust backend to `MainActivity`. The dashboard receives host metadata, recent connections and session identifiers. Terminal thumbnails are opt-in. The Android side handles forms, keys, passwords, system authentication, the file picker, config import and export, JSch SSH and SFTP, and foreground sessions. A separate WebView runs the bundled xterm.js terminal.
- An upgrade signed by the same key keeps the app ID, preferences, account keys and Keystore alias used in 0.1.6. Each phone has its own host list and credentials. Use **Settings → Backup & Restore** to transfer host profiles, SSH keys and passwords, or **Settings → SSH Config** for plain OpenSSH files.

## Connecting

1. Add a hostname or unbracketed IP, port and username. The display name is optional. Accounts on the same endpoint are stored separately.
2. Leave the password blank to type it at connection time. Entering one when editing a host requests system authentication and stores encrypted data using Android Keystore. Using or revealing a saved password requires a new biometric or screen-lock check.
3. Verify the first SHA-256 host fingerprint with the administrator before accepting it. A changed fingerprint blocks authentication. After independently confirming a rotation, remove the previous pin under **Edit Host → Host key fingerprint**. All users on that host and port share this pin.
4. Use the keyboard button and scrollable shortcut bar for shell input. Back returns to the previous tab. **Hosts** always returns to the host list. Both keep the shell connected. Open **Connections** and tap a running session to resume it, or start another connection from **Hosts**. **Disconnect** closes only the displayed session. The notification action closes all sessions. The service buffers up to 128 KiB of recent terminal output per session. The foreground service sets the SSH heartbeat to 60 seconds by default. Set the interval to 0 to disable heartbeats. Network changes, process termination and device power management can interrupt a session.

## Host management

Open **Hosts** to see saved SSH hosts and groups on this device. Tap a row to connect, or use its overflow menu to edit, test, connect with a key, reveal a saved password or delete the host. Use **+** to add one. In the editor, enter an optional group name or choose an existing group. Android encrypted backups preserve groups when transferred between Android devices. Search by alias, group, hostname, user, port or note. Tap the sort icon to reverse the alias order.

**Connections** shows running sessions and up to five recent successful connections. Use **Clear** to erase local history. Search for a saved profile or enter `ssh user@host -p 2222` for a quick connection. The app parses the destination and does not execute arbitrary commands. Matching accounts use the saved route. For a new address, the connection is temporary and the password is not saved.

 **TCP Test** checks port reachability without logging in. **Settings → Global keepalive** controls the heartbeat and missed reply limit. Choose a preset (60s × 3, 20s × 10 or 120s × 3) or enter custom values. Blank per-host fields inherit those values. Existing 0.1.6 profiles keep their explicit interval until you clear it. An explicit per-host interval overrides the default, as on desktop.

### SSH config files

Use **Settings → SSH Config → Import Config** for a single file. Choose **Import folder with Includes** to select a folder containing `config` and its referenced files. **Read archived desktop config** unlocks the manual files from an imported desktop backup. Review the resulting hosts before saving.

The importer reads explicit host names, wildcard defaults, `User`, `HostName`, `Port`, `IdentityFile`, `CertificateFile`, `TCPKeepAlive`, server-alive settings and `ProxyJump`. It resolves relative and `~/.ssh/` Include paths within the selected directory. It supports `Match host`, `originalhost`, `user`, `localuser`, `final` and `all`. This produces a snapshot. Import again to read newly added hosts after editing files.

The app rejects unsupported Match conditions, including `exec`, and skips hosts requiring a ProxyCommand. It never runs shell commands from imported configuration. Other unsupported options are ignored. Config imports are limited to 1 MiB and 500 new profiles at a time. Export includes aliases, effective keepalive values, key and certificate paths and jump routes. Transfer actual credentials in an encrypted backup.

For an unsaved password, check **Save password after successful login** to authenticate with Android and stage an encrypted copy. The app stores it after the password login opens a shell. **Saved · Verified** means a saved password or a newly saved password successfully opened a shell. TCP tests, temporary passwords and key logins do not verify saved passwords. A rejected saved password pauses autofill for that account. Reconnect and check **Replace password and resume autofill after login** to replace it on success.

## Encrypted backup

### Move desktop hosts to Android

1. On the updated desktop, select **Backup & Restore → Export Backup**. Use an encrypted `.sshk` backup with linked private keys and SSH user certificates. Include the gateway profile along with every host that uses it. Keep the generated recovery code separately.
2. On Android, open **Settings → Backup & Restore → Import Backup**, select the file and enter the recovery code. Older encrypted backups use their original passphrase. The desktop account password stays on the computer.
3. Review the destinations and jump routes. Choose whether to restore passwords, SSH keys and user certificates, global keepalive, appearance and trusted server keys. Only restore trust from a verified backup. The app asks for device authentication when it saves each password, unique private key or desktop configuration archive. Canceling verification discards the staged changes.
4. Tap the destination. For example, a target at `127.0.0.1:6022` with `ProxyJump example-gateway` goes through the saved gateway. Unlock each saved credential when prompted. An encrypted private key still requires its own passphrase.

Reimport can fill in missing passwords and keys without replacing existing ones. Each alias for the same username, hostname and port has a separate credential slot. Reimporting the same alias keeps the existing credentials. Conflicting routes and unresolved gateways are skipped. Link a default key that has no explicit IdentityFile in **Edit Host**. Legacy plain `.sshk.json` imports can contain readable passwords and carry no key files. Delete plaintext backups after use.

### SSH user certificates

For a certificate-authenticated jump host, open **Edit Host** on the gateway. Attach the matching OpenSSH user certificate using **Choose certificate (-cert.pub)** and tap **Save**. Link the matching SSH private key or choose it at connection time. Each alias can use its own certificate, even when several aliases share one key. Use **Remove certificate** to detach it. When the certificate expires, choose the replacement and save again.

Encrypted backups from updated desktop apps include linked certificates. Reimporting a new backup can repair an older import missing a certificate if the same private key is already linked. Existing certificates stay in place. Plain SSH configuration imports preserve the certificate path only. Android cannot open a path on your computer. Use a new encrypted backup or select the certificate file on the phone. A user certificate is separate from the server fingerprint you verify at first connection.

### Return to desktop

Select **Settings → Backup & Restore → Export Backup** and review the selection. Save the generated recovery code separately before writing the encrypted `.sshk` file (up to 16 MiB). Remembering it with the device lock lets this installation unlock that exact backup. Another device or a reinstalled app needs the code. Anyone holding the code and file can read the backup.

The encrypted format preserves shared private keys, public keys, per-alias SSH user certificates, desktop default keys and their certificates, host settings, supported server keys, global keepalive and appearance. Desktop manual config and Include files can be kept as an encrypted archive for transfer back to desktop. Android keeps the first archive and never executes it. Open **SSH Config → Read archived desktop config** to preview those hosts separately.

### Authentication and routing

- **Connect with key** opens the file picker. Choose an OpenSSH or PEM key up to 256 KiB and optionally save it with the device lock. Select a saved key or switch back to password login under **Edit Host**. Use **Settings → Saved SSH keys** to review linked hosts and delete unused keys. Passphrases for encrypted private keys are never saved.
- **Edit Host → Jump host** selects a gateway, including a gateway with a jump of its own. For an explicit chain, enter aliases in order, for example `edge,relay`. In **Connections** you can also enter `ssh -J edge,relay user@host -p 2222`. Each gateway needs its own saved profile. A username or port specified on a hop must match its profile. Missing, ambiguous or circular routes stop the connection. The app checks the fingerprint on each hop and supports up to 32 gateways.
- **Interactive login** requests keyboard-interactive authentication. Normal password and key logins also support a second challenge. Check the displayed account before answering. Verification codes stay out of saved passwords and backups.
- **Forward SSH agent once** prompts before sharing access to the selected key for a single destination session. A remote process can request signatures while the connection is active. Only use this with trusted hosts. Gateways never receive agent forwarding automatically.
- **Trusted server keys** are optional on import. Android supports explicit and hashed OpenSSH known_hosts names for matching endpoints, with one ECDSA, RSA/SHA-2 or Ed25519 pin per hostname and port. Existing pins take precedence. Files containing CA or revocation markers are skipped. Old fingerprint-only pins can be exported after a successful reconnection records the public key.
- Host metadata, public keys, user certificates and fingerprints stay in app preferences. Android Keystore protects saved passwords, private keys, recovery codes and archived desktop configuration. Hardware-backed OpenSSH security keys require a separate hardware integration and are unsupported.

## Port forwarding

Open **Ports → Add** in the terminal shortcut bar. Select an active entry to stop it. Disconnecting closes the session’s forwarding rules.

- **Local** (`-L`) listens on the phone and connects to the destination from the SSH server.
- **Remote** (`-R`) requests a listener on the server and connects to the destination from the phone. The server controls the final bind policy.
- **Dynamic** (`-D`) provides a SOCKS5 TCP proxy on the phone. It supports CONNECT requests with hostnames, IPv4 or IPv6 destinations.

Listeners request `127.0.0.1`. Other apps on the same phone may reach a local or dynamic listener.

## Files and preferences

**Files** opens SFTP on the current authenticated session. Tap a directory to browse or a file to download using Android's file picker. **Upload** prompts for a local document and destination filename. Upload checks for an existing name and stages a temporary file before renaming. Symlinks and special files are hidden. The server must enable the SFTP subsystem.

**Settings → Appearance** uses the desktop light and dark themes for both the dashboard and terminal. **System** follows the Android light or dark preference. **Terminal** controls font size, terminal type, shortcut bar and scrollback size. The terminal type applies to new connections. When multiple shells are active, use the tab strip to switch. Tap **Files** for SFTP.

**Session previews** are off by default. When enabled, leaving a terminal captures a small in-memory thumbnail that may show sensitive output. Disconnecting or turning previews off clears these images.

## Android updates

The app checks the latest stable GitHub release on startup. Open **Settings → About** to see the installed version and check for updates. A dot on Settings indicates an available or pending update. You can also check manually. Download the APK in the app and wait for verification. The app checks the file size, SHA-256 digest, application ID, version name, increasing Android version code and signing certificate against the installed app.

Disconnect active sessions before tapping **Install Update**. Android may ask you to allow installs from SSH Keeper. Confirm in the Android installer. Canceling leaves the installed version unchanged. Older builds that only open GitHub need one manual APK upgrade first. The preview uses a separate application ID and cannot update to the stable APK in place. Locally signed builds need a matching signing key.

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

The smoke test requires Paramiko and runs a temporary loopback SSH server against the Java connection class. It also requires ssh-keygen. It checks two users on the same port, terminal I/O, authentication errors, concurrent sessions, two gateways, interactive verification after key authentication, session agent forwarding, local, remote and dynamic port forwarding, and SFTP transfers.

The dashboard test runs the desktop preview and the mobile React bundle with simulated Tauri responses in Chrome. The backup test runs the native UI tests and exchanges an encrypted test file with the desktop Rust core in both directions. The native UI tests require Maven, JDK 17 and Paramiko. They use Robolectric with Android 15, a stand-in for TauriActivity and a temporary local SSH server. The terminal test runs the packaged HTML and JavaScript in headless Chrome. Set CHROME to override the google-chrome executable. These tests do not replace on-device validation of biometrics, system file providers, WebView input methods or background restrictions.

For device testing, verify login, initial trust and changed-key refusal, cancellation of system authentication, keyboard and rotation, and resumption after backgrounding. Test both notification and in-app disconnect. Confirm no credentials are carried over when changing usernames.
