# SSH Keeper

A cross-platform (Windows / macOS / Linux) SSH password manager and keepalive helper built with **Rust + Tauri 2**, designed for **VS Code Remote-SSH**.

## Features

- **Seamless VS Code Remote-SSH Auto-Fill & Auto-Record**
  - Automatically fills stored SSH passwords via OpenSSH `SSH_ASKPASS` — zero prompts on repeat connections or reconnects.
  - When connecting to a new host in VS Code, delegates to VS Code's native top-bar password prompt and automatically saves the entered password encrypted.
  - Supports `ProxyJump` bastion hosts with per-host credential keys.
- **Opt-In SSH Keepalive**
  - Disabled by default; toggle global keepalive with one click or override per host.
  - Safely syncs a managed block into `~/.ssh/config` (never touching your manual entries) and injects keepalive options on connection.
- **Secure Credential Storage & OS-Verified Reveal**
  - Stores passwords in the OS native credential store (Windows Credential Manager / macOS Keychain / Linux Keyring) with AES-256-GCM encrypted file fallback.
  - Viewing a saved password in the GUI or CLI requires OS account verification (Windows Hello / CredUI, macOS login password, Linux Polkit / sudo), while automated VS Code connections remain completely prompt-free.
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
- **Standalone CLI (optional)**: `ssh-keeper-cli-*`

## Updating the desktop app

Users of v0.1.1 and earlier must run the new installer once. Keep the same installation format. From v0.1.4 onward, select **Check Updates → Update & Restart**. SSH Keeper verifies the package signature and version before installing. A system permission prompt may appear. Saved hosts and credentials stay in place.

The release workflow signs Windows NSIS and MSI installers, the macOS app archive, and Linux AppImage and DEB packages. It also keeps the manual installer links in `latest.json` for older clients. The macOS DMG is for manual installation.

For automatic publishing, set the GitHub Actions secret `TAURI_SIGNING_PRIVATE_KEY` to the private key matching the public key in `apps/desktop/src-tauri/tauri.conf.json`. For an encrypted key, set `TAURI_SIGNING_PRIVATE_KEY_PASSWORD` too. Back up the key securely and reuse it across releases. The tag must match the desktop Cargo and Tauri versions.

Without a repository signing key, Actions builds the packages and leaves publication to the maintainer. Extract all three build artifacts into `all-assets/`, then run `node .github/scripts/sign-updates.mjs` from the repository root with `GITHUB_REPOSITORY`, `GITHUB_REF_NAME` and the signing variables set locally. Publish the packages together with the generated `latest.json`.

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
