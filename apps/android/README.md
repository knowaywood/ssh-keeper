# SSH Keeper for Android

The Android 11+ app runs a bundled React dashboard in Tauri 2. It works independently of Termux, a desktop or a remote web application. The default APK targets ARM64 phones and tablets. An x86-64 build is available on demand for compatible devices and emulators.

## Shared code and Android integration

- The desktop and mobile apps share base styles in `packages/ui`, data types in `packages/types` and Tauri calls in `packages/api`. The desktop frontend supplies the Vite toolchain. Each platform supplies its own actions and layout.
- Both Rust backends use `ssh-keeper-core` for host profiles, credential keys, credential status, effective keepalive display and TCP checks. Android builds the core with desktop storage, launcher and OS integrations disabled.
- `KeeperPlugin.kt` connects the Android Rust backend to `MainActivity`. The dashboard receives host metadata, recent connections and session identifiers. Terminal thumbnails are opt-in. The Android side handles forms, keys, passwords, system authentication, the file picker, config import and export, JSch SSH and SFTP, and foreground sessions. A separate WebView runs the bundled xterm.js terminal.
- An upgrade signed by the same key keeps the app ID, preferences, account keys and Keystore alias used in 0.1.6. Each phone has its own host list and credentials. Use **Settings → Backup & Restore** to transfer host profiles, SSH keys and passwords, or **Settings → SSH Config** for plain OpenSSH files.

## Connecting

1. Add a hostname or unbracketed IP, port and username. The display name is optional. Accounts on the same endpoint are stored separately.
2. Leave the password blank to type it at connection time. Android Keystore encrypts saved credentials. Saving or using a password or SSH key, including on a jump host, does not prompt for phone verification. The server may still require a password, a key passphrase or an additional challenge.
3. Verify the first SHA-256 host fingerprint with the administrator before accepting it. A changed fingerprint blocks authentication. After independently confirming a rotation, remove the previous pin under **Edit Host → Host key fingerprint**. All users on that host and port share this pin.
4. Tap the keyboard icon to show or hide the keyboard. Swipe the shortcut bar sideways for more keys. When reading earlier output, tap the down arrow over the terminal to return to the latest line. Android Back returns to the previous tab. The top-left arrow returns to **Hosts**. Both keep the shell connected. Open **Connections** and tap a running session to resume it, or start another connection from **Hosts**. The power icon asks for confirmation before disconnecting the displayed session. The notification action closes all sessions.

### Switching apps

The foreground service keeps live connections open and buffers up to 128 KiB of recent output per session while the terminal is hidden. On return, the terminal displays the missing output. If the screen was recreated or the buffer overflowed, the terminal rebuilds from the retained output.

Each jump host and destination uses its own SSH heartbeat setting. The default interval is 60 seconds. When SSH Keeper leaves the screen, each enabled connection sends a heartbeat immediately and uses the shorter of its configured interval and 15 seconds until you return. This can increase battery use on mobile data. Set an interval to 0 to disable heartbeats for that connection.

Network changes, process termination and device power management can still interrupt a session. **Reconnect** starts a new shell. To preserve a long-running task through a network outage, run it inside a terminal multiplexer such as `tmux` on the server.

## Host management

Open **Hosts** to manage connections. Tap a host name or **Terminal** to start a shell. **Resume** reopens the most recently created running session for that host. Use **Connections** to choose among several sessions. Tap **Backup** to import or export an encrypted backup.

Tap the sliders beside the search field to filter by group, change the sort order or switch between detailed and compact views. **Add Host** starts with the selected group. The editor also lets you enter a new group name. Android encrypted backups preserve groups between Android devices. Search by alias, group, hostname, user, port, jump route, note, key label or remote directory.

Each card shows credential status and the effective keepalive. Detailed cards also show the jump route, notes, remote directory and shortcuts for common actions. The app remembers the layout and sort order. Open the three-dot menu for full details, alternative login methods, editing and deletion. **Pin to Top** keeps a host above unpinned results in either sort direction. Use **Unpin Host** to return it to the normal order.

**Connections** shows running sessions and up to five recent successful connections. Tap a session to resume it or tap its power icon and confirm **Disconnect** to close just that session. Saved hosts and recent connections stay in place. Concurrent sessions for one host have matching numbers on the cards, terminal tabs and disconnect prompts. Closing a session leaves the other numbers unchanged. Use **Clear** to erase local history. Search for a saved profile or enter `ssh user@host -p 2222` for a quick connection. The app parses the destination and does not execute arbitrary commands. Matching accounts use the saved route. For a new address, the connection is temporary and the password is not saved.

When an established session ends unexpectedly, use **Reconnect** on Hosts or Connections to start a fresh login. The most recent interruption is shown. Reconnecting uses the current saved profile or prompts for the temporary account password again. Shell history, running processes, port forwards and one-time agent forwarding are not replayed.

**Ping** checks TCP port reachability without logging in. This check is available for direct connections only. The **Global keepalive** switch changes the default for new connections. Tap the label to edit the heartbeat and missed reply limit. Choose a preset (60s × 3, 20s × 10 or 120s × 3) or enter custom values. Blank per-host fields inherit those values. Existing 0.1.6 profiles keep their explicit interval until you clear it. An explicit per-host interval overrides the default, as on desktop.

**View password** requires device verification each time, as on desktop. The dialog shows the alias and account. Tap **Copy** to copy the value or **Hide now** to close it. It closes after 30 seconds or when you leave the app. The app allows screenshots, including on the password, terminal and recovery code screens. Check images before sharing.

### SSH config files

Use **Settings → SSH Config → Import Config** for a single file. Choose **Import folder with Includes** to select a folder containing `config` and its referenced files. **Read archived desktop config** unlocks the manual files from an imported desktop backup. Review the resulting hosts before saving.

The importer reads explicit host names, wildcard defaults, `User`, `HostName`, `Port`, `IdentityFile`, `CertificateFile`, `TCPKeepAlive`, server-alive settings and `ProxyJump`. It resolves relative and `~/.ssh/` Include paths within the selected directory. It supports `Match host`, `originalhost`, `user`, `localuser`, `final` and `all`. This produces a snapshot. Import again to read newly added hosts after editing files.

The app rejects unsupported Match conditions, including `exec`, and skips hosts requiring a ProxyCommand. It never runs shell commands from imported configuration. Other unsupported options are ignored. Config imports are limited to 1 MiB and 500 new profiles at a time. Exporting a config requires device verification. Export includes aliases, effective keepalive values, key and certificate paths and jump routes. Transfer actual credentials in an encrypted backup.

For an unsaved password, check **Save password after successful login** to stage an encrypted copy. The app stores it after the password login opens a shell. **Saved · Verified** means a saved password or a newly saved password successfully opened a shell. TCP tests, temporary passwords and key logins do not verify saved passwords. A rejected saved password pauses autofill for that account. Reconnect and check **Replace password and resume autofill after login** to replace it on success.

## Encrypted backup

### Move desktop hosts to Android

1. On the updated desktop, select **Backup & Restore → Export Backup**. Use an encrypted `.sshk` backup with linked private keys and SSH user certificates. Include the gateway profile along with every host that uses it. Keep the generated recovery code separately.
2. On Android, open **Settings → Backup & Restore → Import Backup**, select the file and enter the recovery code. Older encrypted backups use their original passphrase. The desktop account password stays on the computer.
3. Review the destinations and jump routes. Choose whether to restore passwords, SSH keys and user certificates, global keepalive, appearance and trusted server keys. Only restore trust from a verified backup. Import does not ask for device verification. This installation can use a recovery code it remembered when exporting the file.
4. Tap the destination. For example, a target at `127.0.0.1:6022` with `ProxyJump example-gateway` goes through the saved gateway. An encrypted private key still requires its own passphrase.

Reimport can fill in missing passwords and keys without replacing existing ones. Each alias for the same username, hostname and port has a separate credential slot. Reimporting the same alias keeps the existing credentials. Conflicting routes and unresolved gateways are skipped. Link a default key that has no explicit IdentityFile in **Edit Host**. Legacy plain `.sshk.json` imports can contain readable passwords and carry no key files. Delete plaintext backups after use.

### SSH user certificates

For a certificate-authenticated jump host, open **Edit Host** on the gateway. Attach the matching OpenSSH user certificate using **Choose certificate (-cert.pub)** and tap **Save**. Link the matching SSH private key or choose it at connection time. Each alias can use its own certificate, even when several aliases share one key. Use **Remove certificate** to detach it. When the certificate expires, choose the replacement and save again.

Encrypted backups from updated desktop apps include linked certificates. Reimporting a new backup can repair an older import missing a certificate if the same private key is already linked. Existing certificates stay in place. Plain SSH configuration imports preserve the certificate path only. Android cannot open a path on your computer. Use a new encrypted backup or select the certificate file on the phone. A user certificate is separate from the server fingerprint you verify at first connection.

### Return to desktop

Select **Settings → Backup & Restore → Export Backup** and review the selection. Save the generated recovery code separately before writing the encrypted `.sshk` file (up to 16 MiB). Select **Remember code on this phone** to let this installation unlock that exact backup. Another device or a reinstalled app needs the code. Anyone holding the code and file can read the backup.

One device verification covers the export, including remembering its recovery code. The app uses Android Keystore to protect a device-local key. Each credential is separately encrypted and bound to its identifier. The next export or password reveal requires fresh verification.

**Upgrading older credentials.** If the app reports an older credential, run **Export Backup** once with the affected passwords, keys and desktop configuration included. Android requires a separate verification for each original per-use credential during this export. Credentials saved with the earlier batch update share a single check. Saving the file upgrades the included credentials for subsequent connections. You can also save the credentials again. Older app builds cannot read upgraded local credentials. Keep your original backup and recovery code. Enter the recovery code manually for backups remembered by older versions.

If the file chooser is canceled, local credentials stay unchanged. After a failed write, retry with a different location and the same recovery code. This retry does not request another check.

The encrypted format preserves shared private keys, public keys, per-alias SSH user certificates, desktop default keys and their certificates, host settings, supported server keys, global keepalive and appearance. Desktop manual config and Include files can be kept as an encrypted archive for transfer back to desktop. Android keeps the first archive and never executes it. Open **SSH Config → Read archived desktop config** to preview those hosts separately.

### Authentication and routing

- **Connect with key** opens the file picker. Choose an OpenSSH or PEM key up to 256 KiB and optionally save it on this phone. Select a saved key or switch back to password login under **Edit Host**. Use **Settings → Saved SSH keys** to review linked hosts and delete unused keys. Passphrases for encrypted private keys are never saved.
- **Edit Host → Jump host** selects a gateway, including a gateway with a jump of its own. For an explicit chain, enter aliases in order, for example `edge,relay`. In **Connections** you can also enter `ssh -J edge,relay user@host -p 2222`. Each gateway needs its own saved profile. A username or port specified on a hop must match its profile. Missing, ambiguous or circular routes stop the connection. The app checks the fingerprint on each hop and supports up to 32 gateways.
- **Interactive login** requests keyboard-interactive authentication. Normal password and key logins also support a second challenge. Check the displayed account before answering. Verification codes stay out of saved passwords and backups.
- **Forward SSH agent once** prompts before sharing access to the selected key for a single destination session. A remote process can request signatures while the connection is active. Only use this with trusted hosts. Gateways never receive agent forwarding automatically.
- **Trusted server keys** are optional on import. Android supports explicit and hashed OpenSSH known_hosts names for matching endpoints, with one ECDSA, RSA/SHA-2 or Ed25519 pin per hostname and port. Existing pins take precedence. Files containing CA or revocation markers are skipped. Old fingerprint-only pins can be exported after a successful reconnection records the public key.
- Host metadata, public keys, user certificates and fingerprints stay in app preferences. Android Keystore protects saved passwords, private keys, recovery codes and archived desktop configuration. Hardware-backed OpenSSH security keys require a separate hardware integration and are unsupported.

## Port forwarding

Tap the two opposing arrows in the terminal header to open **Ports**, then tap **Add**. Select an active entry to stop it. Disconnecting closes the session’s forwarding rules.

- **Local** (`-L`) listens on the phone and connects to the destination from the SSH server.
- **Remote** (`-R`) requests a listener on the server and connects to the destination from the phone. The server controls the final bind policy.
- **Dynamic** (`-D`) provides a SOCKS5 TCP proxy on the phone. It supports CONNECT requests with hostnames, IPv4 or IPv6 destinations.

Listeners request `127.0.0.1`. Other apps on the same phone may reach a local or dynamic listener.

## Files and preferences

**Files** opens SFTP on the current authenticated session. Tap a directory to browse or a file to download using Android's file picker. **Upload** prompts for a local document and destination filename. Upload checks for an existing name and stages a temporary file before renaming. Symlinks and special files are hidden. Transfers show bytes and, when the size is known, a progress bar with a percentage. The server must enable the SFTP subsystem.

**Settings → Appearance** sets the dashboard to Dark, Light or System. The terminal always uses a black background and dark toolbars. Under **Settings → Terminal** you can also customize the shortcut bar, scrollback size and terminal type. The terminal type applies to new connections. When multiple shells are active, use the tab strip to switch. Tap the folder icon for SFTP. Long-press a toolbar icon for its label.

Pinch the terminal to resize the text. All hosts share the same font size. For one-pixel steps, swipe to the end of the shortcut bar and tap **A−** or **A+**. **Settings → Terminal → Font size** lets you choose 4–40 px or restore the 12 px default.

Hold a word to select it or hold and drag to select a range. Release to copy or paste. Paste strips trailing line breaks and asks before sending embedded line breaks or tabs.

Tap the **Quick commands** icon next to the keyboard to save a single line. Tap a saved command to insert it, then press Enter to run it. Hold an entry to edit or delete it. Commands are encrypted locally. Commands and pinned hosts are device preferences and stay out of exported backups.

**Session previews** are off by default. When enabled, leaving a terminal captures a small in-memory thumbnail that may show sensitive output. Disconnecting or turning previews off clears these images.

## Android updates

The app checks the latest stable GitHub release on startup. Open **Settings → About** to see the installed version and check for updates. A dot on Settings indicates an available or pending update. You can also check manually. Download the APK in the app and wait for verification. The app checks the file size, SHA-256 digest, application ID, version name, increasing Android version code and signing certificate against the installed app.

Disconnect active sessions before tapping **Install Update**. Android may ask you to allow installs from SSH Keeper. Confirm in the Android installer. Canceling leaves the installed version unchanged. Older builds that only open GitHub need one manual APK upgrade first. The preview uses a separate application ID and cannot update to the stable APK in place. Locally signed builds need a matching signing key.

## Build and test

On Linux x86-64, install Rust with rustup, Node.js 22 with npm, JDK 17, Gradle 8.14.3, Android SDK Platform 36, Build Tools 35.0.0, NDK 27.2.12479018, curl, unzip and tar. Set `ANDROID_HOME` to the SDK directory. The default NDK path is `$ANDROID_HOME/ndk/27.2.12479018`. Set `NDK_HOME` to override it. Run the following from the repository root.

```sh
rustup target add aarch64-linux-android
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

The build script verifies the downloaded JSch, Bouncy Castle and xterm archives, compiles the frontend and the selected Rust target, and assembles the app with Gradle. It checks that the APK contains only the requested ABI before signing. The default output is `target/android/ssh-keeper-android.apk` (ARM64). The standalone APK compresses DEX files and native libraries for download. Android extracts the native library during installation.

For a separate x86-64 APK, run the following after installing the frontend dependencies.

```sh
rustup target add x86_64-linux-android
KEEPER_ANDROID_ABI=x86_64 apps/android/build.sh
```

This writes `target/android/ssh-keeper-android-x86_64.apk` and leaves the ARM64 APK in place. The same suffix applies to preview builds.

Keep `target/android/signing/local.p12` private and back it up before cleaning the build directory if you plan to update the same installation. This development key uses a fixed test password. To sign for distribution, set ANDROID_RELEASE_KEYSTORE to the absolute path of a separate protected keystore and supply ANDROID_RELEASE_PASSWORD through the environment.

For GitHub releases, stage the release-signed ARM64 `ssh-keeper-android.apk` in `all-assets/` before generating `latest.json`. The Android entry in the manifest tracks that filename. Include `ssh-keeper-android-x86_64.apk` only when requested. New x86-64 builds check the latest release for that exact asset. Users of the older dual-architecture APK on x86-64 should install the first matching x86-64 update manually.

The smoke test requires Paramiko and runs a temporary loopback SSH server against the Java connection class. It also requires ssh-keygen. It checks two users on the same port, terminal I/O, authentication errors, concurrent sessions, two gateways, interactive verification after key authentication, session agent forwarding, local, remote and dynamic port forwarding, and SFTP transfers.

The dashboard test runs the desktop preview and the mobile React bundle with simulated Tauri responses in Chrome. The backup test runs the native UI tests and exchanges an encrypted test file with the desktop Rust core in both directions. The native UI tests require Maven, JDK 17 and Paramiko. They use Robolectric with Android 15, a stand-in for TauriActivity and a temporary local SSH server. The terminal test runs the packaged HTML and JavaScript in headless Chrome. Set CHROME to override the google-chrome executable. These tests do not replace on-device validation of biometrics, system file providers, WebView input methods or background restrictions.

For device testing, verify login, initial trust and changed-key refusal, cancellation of system authentication, keyboard and rotation, and resumption after backgrounding. Test both notification and in-app disconnect. Confirm no credentials are carried over when changing usernames.
