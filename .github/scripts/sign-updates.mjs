import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, readFileSync, writeFileSync, unlinkSync, statSync } from "node:fs";
import { join } from "node:path";

const desktop = "apps/desktop";
const config = JSON.parse(readFileSync(`${desktop}/src-tauri/tauri.conf.json`, "utf8"));
const { version } = config;
const { GITHUB_REF_NAME: tag, GITHUB_REPOSITORY: repo } = process.env;
const cargo = readFileSync(`${desktop}/src-tauri/Cargo.toml`, "utf8");
const cargoVersion = cargo.match(/^version\s*=\s*"([^"]+)"/m)?.[1];
if (tag !== `v${version}` || version !== cargoVersion) {
  throw new Error("Tag and desktop versions must match");
}
if (!process.env.TAURI_SIGNING_PRIVATE_KEY) throw new Error("Missing TAURI_SIGNING_PRIVATE_KEY");

const releases = `https://github.com/${repo}/releases`;
const base = `${releases}/download/${tag}/ssh-keeper-gui-`;
const assets = {
  "windows-x86_64-nsis": "windows-x64-setup.exe",
  "windows-x86_64-msi": "windows-x64.msi",
  "darwin-aarch64-app": "macos-arm64.app.tar.gz",
  "linux-x86_64-appimage": "linux-x64.AppImage",
  "linux-x86_64-deb": "linux-x64.deb",
  "linux-aarch64-deb": "linux-arm64.deb",
};

// Minisign public keys and signatures contain the same 8-byte key ID.
function keyId(encoded) {
  const line = Buffer.from(encoded, "base64").toString().split("\n")[1];
  return Buffer.from(line, "base64").subarray(2, 10);
}

const platforms = {};
for (const [target, name] of Object.entries(assets)) {
  const file = join("all-assets", `ssh-keeper-gui-${name}`);
  if (!statSync(file).size) throw new Error(`Empty package: ${name}`);
  execFileSync(`${desktop}/node_modules/.bin/tauri`, [
    "signer", "sign", "--app-version", version, file,
  ]);
  const signature = readFileSync(file + ".sig", "utf8").trim();
  if (!keyId(signature).equals(keyId(config.plugins.updater.pubkey))) {
    throw new Error("Signing key does not match the updater public key");
  }
  platforms[target] = { url: base + name, signature };
  unlinkSync(file + ".sig");
}

// Preserve the manual installer links consumed by v0.1.1.
const manifest = {
  version,
  release_url: `${releases}/tag/${tag}`,
  notes: `SSH Keeper ${tag} — signed in-app updates. Your saved hosts and credentials are preserved.`,
  downloads: {
    windows: base + assets["windows-x86_64-nsis"],
    macos: base + "macos-arm64.dmg",
    linux: base + assets["linux-x86_64-appimage"],
  },
  platforms,
};
const apk = join("all-assets", "ssh-keeper-android.apk");
if (existsSync(apk)) {
  const bytes = readFileSync(apk);
  if (!bytes.length) throw new Error("Empty Android package");
  manifest.android = {
    size: bytes.length,
    digest: "sha256:" + createHash("sha256").update(bytes).digest("hex"),
  };
}
writeFileSync("all-assets/latest.json", JSON.stringify(manifest, null, 2) + "\n");
