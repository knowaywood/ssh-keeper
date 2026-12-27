import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtempSync, mkdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

test("sign all installer formats and preserve v0.1.1 download links", (t) => {
  const cwd = mkdtempSync(join(tmpdir(), "keeper-sign-"));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const desktop = join(cwd, "apps/desktop");
  const tauri = join(desktop, "src-tauri");
  const assets = join(cwd, "all-assets");
  mkdirSync(tauri, { recursive: true });
  mkdirSync(assets);
  symlinkSync(resolve("apps/desktop/node_modules"), join(desktop, "node_modules"), "dir");

  // Use an ephemeral key and never pass repository secrets to this test.
  const env = { PATH: process.env.PATH, HOME: cwd, GITHUB_REPOSITORY: "test/keeper",
    GITHUB_REF_NAME: "v0.1.4", TAURI_SIGNING_PRIVATE_KEY_PASSWORD: "" };
  const key = join(cwd, "test.key");
  execFileSync(join(desktop, "node_modules/.bin/tauri"),
    ["signer", "generate", "--ci", "-p", "", "-w", key], { cwd, env });
  env.TAURI_SIGNING_PRIVATE_KEY = readFileSync(key, "utf8").trim();
  const pubkey = readFileSync(key + ".pub", "utf8").trim();
  writeFileSync(join(tauri, "tauri.conf.json"), JSON.stringify({
    version: "0.1.4", plugins: { updater: { pubkey } },
  }));
  writeFileSync(join(tauri, "Cargo.toml"), '[package]\nversion = "0.1.4"\n');
  const formats = {
    "windows-x86_64-nsis": "windows-x64-setup.exe",
    "windows-x86_64-msi": "windows-x64.msi",
    "darwin-aarch64-app": "macos-arm64.app.tar.gz",
    "linux-x86_64-appimage": "linux-x64.AppImage",
    "linux-x86_64-deb": "linux-x64.deb",
    "linux-aarch64-deb": "linux-arm64.deb",
  };
  for (const name of [...Object.values(formats), "macos-arm64.dmg"]) {
    writeFileSync(join(assets, "ssh-keeper-gui-" + name), name);
  }

  const script = fileURLToPath(new URL("./sign-updates.mjs", import.meta.url));
  const sign = () => execFileSync(process.execPath, [script], { cwd, env, stdio: "pipe" });
  sign();
  const manifest = JSON.parse(readFileSync(join(assets, "latest.json"), "utf8"));
  const base = "https://github.com/test/keeper/releases/download/v0.1.4/ssh-keeper-gui-";
  assert.deepEqual(manifest.downloads, {
    windows: base + formats["windows-x86_64-nsis"],
    macos: base + "macos-arm64.dmg",
    linux: base + formats["linux-x86_64-appimage"],
  });
  for (const [target, name] of Object.entries(formats)) {
    const { url, signature } = manifest.platforms[target];
    assert.equal(url, base + name);
    const comment = Buffer.from(signature, "base64").toString().split("\n")[2];
    assert.ok(comment.endsWith(`\tfile:ssh-keeper-gui-${name}\tversion:0.1.4`));
  }
  assert.equal(manifest.android, undefined);
  // The optional emulator build must never become the default phone update.
  writeFileSync(join(assets, "ssh-keeper-android-x86_64.apk"), "x86_64");
  sign();
  assert.equal(JSON.parse(readFileSync(join(assets, "latest.json"), "utf8")).android, undefined);
  writeFileSync(join(assets, "ssh-keeper-android.apk"), "abc");
  sign();
  assert.deepEqual(JSON.parse(readFileSync(join(assets, "latest.json"), "utf8")).android, {
    size: 3,
    digest: "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
  });
  env.GITHUB_REF_NAME = "v0.1.5";
  assert.throws(sign, /Tag and desktop versions must match/);
});
