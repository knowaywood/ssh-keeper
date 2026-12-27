# SSH Keeper

A cross-platform (Windows / macOS / Linux) SSH password manager and keepalive helper built with **Rust + Tauri 2**, designed for **VS Code Remote-SSH**.

## Features

- **VS Code Remote-SSH Auto-Fill**
  - Only standard password prompts for a matching managed host or jump host can use a saved password. OTP, private key and ambiguous prompts stay manual.
  - With automatic recording enabled, a direct OpenSSH connection can add a new host and password after a matching password authentication result. Replacing a paused password requires explicit confirmation after a successful password retry. Pending responses use per-session encryption.
  - Recording requests verbose OpenSSH diagnostics on eligible direct connections. Unimported aliases that resolve to a different hostname, jump hosts, quiet mode, custom log settings, ambiguous prompts and unsupported diagnostic formats may require manual saving. Disable automatic recording in Settings to save only via the host editor or CLI.
  - **Saved · Unverified** means SSH Keeper has a password but has not observed it succeed. Open a fresh session from **Terminal** in SSH Keeper or through the managed VS Code integration. **Saved · Verified** appears when OpenSSH confirms password authentication for that account. Return to the desktop window to refresh. The status records a past success and resets when you replace the password. Ordinary system SSH sessions outside the wrapper, TCP checks, key-only logins and reused sessions cannot verify a password. With ProxyJump, the target must report its own password success. Quiet or redirected SSH diagnostics can prevent detection.
  - A repeated password request or matching final authentication denial pauses autofill across aliases. After a successful retry, confirm the update to resume or save a password manually. Declining leaves the old credential paused. A saved password can be retried manually once. Cancellation or a rejected correction suppresses further prompts for 30 seconds. Concurrent windows share an in-flight guard that expires after 60 seconds if no authentication result or process exit is observed.
- **Opt-In SSH Keepalive**
  - Disabled by default; toggle global keepalive with one click or override per host.
  - Sync keeps the previous SSH config in a sibling file ending in `.ssh-keeper.bak` and uses atomic replacement.
  - Safely syncs a managed block into `~/.ssh/config` (never touching your manual entries) and injects keepalive options on connection.
- **Secure Credential Storage & OS-Verified Reveal**
  - Stores passwords in the OS native credential store (Windows Credential Manager / macOS Keychain / Linux Keyring) with AES-256-GCM encrypted file fallback.
  - Viewing a saved password in the GUI or CLI requires OS account verification (Windows Hello / CredUI, macOS login password, Linux Polkit / sudo).
- **Auto-Import `~/.ssh/config` & Quick Launch**
  - Automatically reads existing hosts from `~/.ssh/config` on first launch.
  - One-click **VS Code**, **Terminal**, and **TCP Ping** per host, plus signed in-app updates from GitHub Releases.

## Project Structure

```text
ssh-keeper/
├── crates/
│   ├── ssh-keeper-core/   # Shared Rust core (host store, encrypted vault, ~/.ssh/config sync, VS Code binding, OS auth, launcher)
│   └── ssh-keeper-cli/    # Standalone CLI (`ssh-keeper`) and bundled SSH proxy (`ssh-keeper-wrap`)
└── apps/
    └── desktop/           # Tauri 2 + React + TypeScript cross-platform desktop GUI
```

## Download

Download the installer for your platform from [GitHub Releases](https://github.com/knowaywood/ssh-keeper/releases):

- **Windows (x64)**: `ssh-keeper-gui-windows-x64-setup.exe` or `ssh-keeper-gui-windows-x64.msi`
- **macOS (Apple Silicon)**: `ssh-keeper-gui-macos-arm64.dmg`
- **Linux (x64)**: `ssh-keeper-gui-linux-x64.AppImage` or `ssh-keeper-gui-linux-x64.deb`
- **Ubuntu (ARM64)**: `ssh-keeper-gui-linux-arm64.deb` or `ssh-keeper-cli-linux-arm64`
- **Android 11+** — [ARM64 phones and tablets](https://github.com/knowaywood/ssh-keeper/releases/download/v0.1.16/ssh-keeper-android.apk) · [x86-64 devices and emulators](https://github.com/knowaywood/ssh-keeper/releases/download/v0.1.16/ssh-keeper-android-x86_64.apk). [Setup and backup guide](apps/android/README.md)
- **Standalone CLI (optional)**: `ssh-keeper-cli-*`

On Ubuntu ARM64, install the downloaded desktop package with `sudo apt install ./ssh-keeper-gui-linux-arm64.deb`. It includes the VS Code SSH proxy.

On Apple Silicon, open the DMG, drag **SSH Keeper** into **Applications**, eject the image, and launch the app from **Applications**. Builds using the macOS configuration in this branch have an ad hoc signature and lack Apple notarization. If macOS cannot verify the developer, confirm the download came from a trusted release before choosing **System Settings → Privacy & Security → Open Anyway**. If macOS reports damage, stop and compare the DMG's SHA-256 with the release checksum. See [Apple's guidance](https://support.apple.com/102445).

## Moving hosts and passwords between devices

Plain JSON transfers require SSH Keeper 0.1.8 or later on both devices. Version 0.1.7 only supports encrypted backups. If you used SSH Keeper Preview, export your data from that app and import it into SSH Keeper before removing the preview.

On Android use **Settings → Backup & Restore → Export Backup** or **Settings → Backup & Restore → Import Backup**. Keep the recovery code separately. Open **Settings → About** for [Android updates](apps/android/README.md#android-updates). The [Android guide](apps/android/README.md#encrypted-backup) explains device verification, account matching and supported jump hosts. On desktop, open **Backup & Restore** from **SSH Hosts** or **Keepalive & Security**.

### Desktop backup and system account verification

Choose **Export Backup → Verify & Export** and confirm your system account. The desktop app saves an encrypted `.sshk` file in Downloads. By default it includes host profiles, passwords, linked and default SSH keys (including unused private keys), trusted hosts, supported manual configuration files, keepalive and app preferences. Choose **Customize** to exclude items. Host profiles are always included and every export is encrypted.

Earlier `.sshk.json` files can still be imported. They contain readable passwords, so keep them private.

SSH Keeper generates a random recovery code for each encrypted backup and tries to keep it in the local credential vault. Use **Show recovery code** after export and store the code separately from the file. Anyone with both can open the backup. Losing both the local vault and the code makes recovery impossible.

For a local restore, select the file and choose **Preview Import**. Confirm your system account to unlock the backup when its code is available locally. The preview also lets you reveal that code again. On another computer or after reinstalling, choose **Use a recovery code or an older backup password**. Enter the generated code, or the original backup password for an older file. Older clients accept the code in their backup password field.

On the destination desktop, choose **Import Backup** and select a trusted file. Choose **Preview Import**, review the accounts, key paths, host trust and settings, then select **Import & Sync**. Check the summary for unresolved key paths, skipped records and any manual files to review. The importer checks local files without connecting to servers.

If a backup uses a different alias for an existing desktop connection, **Preview Import** compares hostname, username, port and jump route. **Keep local alias** is the default. **Use backup alias** renames the local profile and updates managed jump references. **Keep both** adds the backup profile separately. The two aliases share the saved password for that account. Different ports, users or jump routes remain separate. A first restore into an empty list preserves all distinct aliases in the backup.

**SSH keys** are included by default. Explicit `IdentityFile` and `CertificateFile` paths must be absolute or start with `~/`. The default key option checks `~/.ssh` for `id_ed25519`, `id_ecdsa`, their `_sk` variants, `id_rsa`, `id_dsa` and `id_xmss`, including unused keys. Adjacent `.pub` and `-cert.pub` files are included when present. Each file is limited to 256 KiB. A missing or unreadable referenced private key or explicit certificate stops the selected export. The key's original passphrase remains separate. Hardware tokens, agent-only identities and tunnel processes do not transfer.

**SSH user certificates** travel with linked keys in encrypted desktop backups. The host editor accepts one `CertificateFile` per alias. An explicit path takes precedence over the adjacent `-cert.pub`. For older profiles the exporter also checks matching named `Host` sections in `~/.ssh/config`. If you use wildcards, `Match`, or `Include` to select a custom certificate, enter its path in the host editor before exporting. For a jump connection, set it on the gateway alias.

On restore, SSH Keeper writes the local `CertificateFile` path into the managed block and preserves manual settings. Older backups cannot supply a missing certificate. Export a fresh backup on the working computer with linked keys enabled, then choose **Import & Sync** on the destination. If an earlier restore left the same private key without a certificate, the repair option attaches the certificate without replacing the key. To switch an existing identity or certificate, select the host in the import review.

New hosts and matching accounts missing their key receive restored copies under a fresh `~/.ssh/ssh-keeper-*` directory. On Unix the directory has mode 0700 and keys have mode 0600. Select a matching host to switch to a separate restored key without overwriting its original. Default key installation skips a set if its private key, public key or certificate already exists locally. Conflicting aliases and dependent jump routes are skipped. Existing passwords are preserved. Use updated desktop apps at both ends. The updated [Android client](apps/android/README.md#move-desktop-hosts-to-android) can restore encrypted private keys, [SSH user certificates](apps/android/README.md#ssh-user-certificates), multi-hop routes, matching server keys, keepalive and appearance. It also supports separate aliases for one account, interactive authentication, single-session agent forwarding and [port forwarding](apps/android/README.md#port-forwarding). Older versions may skip these fields.

**Trusted hosts** can be restored to an empty `known_hosts` file. When merging with existing entries, the importer preserves local records, saves a copy before changes and skips conflicting or unverifiable records. Hashed names, wildcards and special markers can prevent automatic merging. Only import trust records from a verified source.

**Manual configuration** is restored separately for review and is never automatically activated. The export strips the managed block and follows simple `Include` paths within `~/.ssh`, including a single filename wildcard such as `config.d/*.conf`. Review paths and commands before enabling manual directives on another device.

**Settings** include global keepalive, theme, tray mode, automatic password recording and automatic acceptance of unknown hosts. If the backup enables automatic acceptance, restoring preferences requires an explicit selection. The vault backend, executable paths, startup registration and VS Code binding remain local.

Desktop imports and exports automatically update the managed section of `~/.ssh/config`. Passwords are excluded from that file. If synchronization fails, **Retry Sync** repeats only the configuration write. Opening VS Code or Terminal from SSH Keeper also restores missing aliases from earlier imports.

For local changes use **Backup & Restore → Advanced SSH Config → Import SSH Config** to read new hosts or **Sync Config** to refresh managed entries.

Managed host profiles are always included. Password transfers preserve paused autofill status. If a vault write fails, some hosts and passwords may already be imported. Resolve the vault error and retry.

The encrypted v1 format uses PBKDF2-HMAC-SHA256 (600,000 iterations), a random salt and AES-256-GCM. Files are limited to 16 MiB.

## Tray mode

In **Keepalive & Security**, enable **Minimize or close to the system tray** and save. It defaults to on for Windows and off for Linux and macOS. Minimizing releases the WebView unless a host editor, unsaved settings or an update needs the window. Closing discards unsaved edits. The next time you open SSH Keeper it reloads your saved hosts.

On Windows the idle tray runs in a separate process mode with a native icon and a blocking message loop. Closing the last window in tray mode exits the desktop process, releasing WebView2. Opening the tray starts a fresh desktop process. If native tray creation fails, SSH Keeper falls back to the Tauri tray. Silent update checks reuse successful release metadata for one hour across launches. Manual checks always contact the release endpoint.

Double-click the Windows tray icon, select **Open SSH Keeper** in the tray menu, or launch the app again to restore it. Select **Quit** to exit completely. VS Code uses the separate SSH proxy and can connect even when the desktop app is closed.

**Start in the system tray at login** is optional, applies immediately and defaults to off. The desktop executable also accepts `--tray` to start without opening a window.

## Updating the desktop app

Users of v0.1.1 and earlier must run the new installer once. Keep the same installation format. From v0.1.4 onward, select **Check Updates → Update & Restart**. SSH Keeper verifies the package signature and version before installing. A system permission prompt may appear. Saved hosts and credentials stay in place.

Starting with v0.1.12, Windows builds embed the proxy in the desktop app. At startup the app verifies a versioned copy under the SSH Keeper configuration directory and switches new terminal sessions and existing SSH Keeper bindings in VS Code to it. Custom SSH paths stay unchanged. If the new proxy fails verification, the app uses the previous verified copy when available. While running, SSH Keeper retries cleanup of busy versions every minute. It also retries on the next launch. Windows in-app updates run quietly after you select **Update & Restart**.

The sidebar shows the running desktop version. On Windows, an in-app update is confirmed after restart only when the requested version is running and the bundled SSH proxy passes its checksum and version checks. EXE installers also record their version at the end of setup. If installation is interrupted, follow the warning in the app and rerun the matching installer if necessary. MSI installations use the running version and proxy checks without the EXE completion record.

When moving from an older installer, Windows may still need to remove the old proxy once. If Windows Setup cannot write `ssh-keeper-proxy.exe`, save your remote work, disconnect VS Code Remote-SSH, exit SSH Keeper terminal sessions and quit SSH Keeper from the tray. Choose **Retry**. If it still fails, cancel setup, check write access to the installation folder and rerun the same installer. Avoid **Ignore**, which can leave an older proxy installed.

The release workflow signs Windows NSIS and MSI installers, the macOS app archive, and Linux AppImage and DEB packages. It also keeps the manual installer links in `latest.json` for older clients. The macOS DMG is for manual installation.

For automatic publishing, set the GitHub Actions secret `TAURI_SIGNING_PRIVATE_KEY` to the private key matching the public key in `apps/desktop/src-tauri/tauri.conf.json`. For an encrypted key, set `TAURI_SIGNING_PRIVATE_KEY_PASSWORD` too. Back up the key securely and reuse it across releases. The tag must match the desktop Cargo and Tauri versions.

Without a repository signing key, Actions builds the packages and leaves publication to the maintainer. Extract all four build artifacts into `all-assets/`, then run `node .github/scripts/sign-updates.mjs` from the repository root with `GITHUB_REPOSITORY`, `GITHUB_REF_NAME` and the signing variables set locally. Publish the packages together with the generated `latest.json`.

## Building from Source

```bash
# 1. Build CLI and bundled SSH proxy
cargo build --release

# 2. Install frontend dependencies and launch desktop app
cd apps/desktop
npm install
npm run tauri dev     # development mode
# or
npm run tauri build   # production installer
```

On Windows x64, stage the embedded proxy after step 1. Run these commands in PowerShell from the repository root and repeat after changing the CLI or bumping the version.

```powershell
New-Item -ItemType Directory -Force apps/desktop/src-tauri/binaries
Copy-Item target/release/ssh-keeper-wrap.exe apps/desktop/src-tauri/binaries/ssh-keeper-proxy-x86_64-pc-windows-msvc.exe
```

## Multiple accounts on one server

Give each account a distinct alias when adding hosts manually. Both `alice@10.0.0.8` and `bob@10.0.0.8` can use the same port. When automatic recording encounters an address already used as an alias, it keeps the original default and assigns the new account a separate alias such as `bob-10.0.0.8-22`.

## CLI Usage

```bash
# Add a host and store its password
ssh-keeper host add gpu-box --host 10.0.0.8 --user alice --port 22

# Bind VS Code Remote-SSH
ssh-keeper vscode bind

# Enable global keepalive (60s interval, 3 max missed)
ssh-keeper keepalive --enabled true --interval 60 --count-max 3

# List hosts or inspect status
ssh-keeper host list
ssh-keeper status

# Reveal a saved password (requires OS account verification)
ssh-keeper host show-password gpu-box

# Restore original VS Code settings
ssh-keeper vscode unbind
```

## License

MIT
