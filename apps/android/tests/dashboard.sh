#!/usr/bin/env bash
# Exercise both production React bundles. Only the Android IPC boundary is mocked.
set -euo pipefail
cd "$(dirname "$0")/../../.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
for platform in android desktop; do
  cp -r "apps/$platform/dist" "$tmp/$platform"
  sed -i -e 's|"/assets/|"./assets/|g' -e '/<head>/a<script src="../test.js"></script>' "$tmp/$platform/index.html"
done
cat >"$tmp/test.js" <<'JS'
const mobile = location.pathname.endsWith("/android/index.html");
const calls = [];
const keep = {enabled:true,server_alive_interval:30,server_alive_count_max:3,tcp_keep_alive:true};
const hosts = ["alice", "bob"].map((user, i) => ({
  profile:{alias:"shared", user, hostname:"192.0.2.1", port:22, notes:i?"work":"home",
    proxy_jump:i?"relay@192.0.2.2:22":null},
  credential_key:user+"@192.0.2.1:22", credential_status:i?"paused":"saved",
  has_password:true, effective_keepalive:keep,
}));
if (mobile) window.__TAURI_INTERNALS__ = {invoke:async (cmd,args) => {
  if (cmd === "get_dashboard") return {ready:true,theme:"light",hosts,defaults:keep,
    sessions:[{id:"abc",address:"bob@192.0.2.1:22",status:"Connected"}]};
  calls.push({cmd,...args});
  if (cmd === "test_host_connection") return {reachable:true,latency_ms:7};
}};
const check = (ok, text) => { if (!ok) throw Error(text); };
const pause = () => new Promise(resolve => setTimeout(resolve,120));
const cards = () => [...document.querySelectorAll(".host-card")];
const search = value => {
  const el = document.querySelector("input[type=search]");
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,"value").set.call(el,value);
  el.dispatchEvent(new Event("input",{bubbles:true}));
};
addEventListener("load", async () => {
  try {
    await pause();
    if (mobile) {
      check(document.documentElement.lang === "en" && document.querySelector("h1").textContent === "My Hosts","English dashboard");
      check(!/\p{Script=Han}/u.test(document.body.innerText),"English labels");
      check(cards().length === 2,"two accounts");
      check(document.documentElement.dataset.theme === "light","theme");
      check(document.body.scrollWidth <= innerWidth,"horizontal overflow");
      const test = [...cards()[0].querySelectorAll("button")].find(b => b.textContent.includes("TCP"));
      test.click();
      await pause();
      check(test.textContent.includes("7 ms") && calls[0].alias === hosts[0].credential_key,"TCP");
      search("WORK");
      await pause();
      check(cards().length === 1 && cards()[0].textContent.includes("bob@"),"search notes");
      check(!cards()[0].textContent.includes("TCP"),"gateway");
      cards()[0].querySelector(".primary").click();
      check(calls[1].action === "connect" && calls[1].id === hosts[1].credential_key,"target");
      document.querySelector(".session").click();
      check(calls[2].action === "session" && calls[2].id === "abc","resume");
      window.dispatchEvent(new Event("keeper-refresh"));
      await pause();
      check(cards().length === 1,"query preserved");
      const backup = [...document.querySelectorAll("nav button")].find(b => b.textContent.includes("Backup"));
      backup.click();
      check(calls[3].action === "backup","backup action");
    } else {
      check(cards().length === 1 && cards()[0].textContent.includes("VS Code"),"desktop");
      search("no match");
      await pause();
      check(!cards().length,"filter");
      search("alice");
      await pause();
      check(cards().length === 1,"restore");
      window.__TAURI_INTERNALS__ = {invoke: async (cmd,args) => {
        if (cmd === "get_dashboard") throw Error("no refresh in preview");
        calls.push({cmd,args});
        if (cmd === "export_backup") return {message:"Saved and synced",sync_error:null,
          recovery_code:args.options ? "generated-test-code" : undefined};
        if (cmd === "unlock_backup") return args.data.endsWith("local") ? "generated-test-code" : null;
        if (cmd === "preview_backup") return {new_hosts:["lab"],matching:["work", "spare"],conflicts:[],repairs:[],
          duplicates:[{local:"office",incoming:"work",account:"bob@host:22",jump:null},
            {local:"relay",incoming:"spare",account:"alice@host:22",jump:"gateway"}],
          existing_keys:[],passwords:1,kept_passwords:0,keys:0,defaults:[],kept_defaults:[],
          known_add:0,known_skip:0,manual:[],keepalive:null,preferences:false};
        if (cmd === "import_backup") return {message:"Added 1 host",sync_error:"Config is read-only"};
        if (cmd === "sync_config") return "Synced 1 host";
        if (cmd === "import_ssh_config") return 2;
        throw Error("Unexpected command");
      }};
      const click = async label => {
        for (let i = 0; i < 12; i++) {
          const button = [...document.querySelectorAll("button")].find(b => b.textContent.trim() === label);
          if (button && !button.disabled) {
            button.click();
            await pause();
            return;
          }
          await pause();
        }
        throw Error("Button unavailable " + label);
      };
      await click("Backup & Restore");
      await click("Export Backup");
      const password = () => document.querySelector('.modal input[type=password]');
      check(!password() && document.querySelectorAll(".export-row").length === 4, "full backup overview");
      check(!document.querySelector(".modal input[type=checkbox]"),"no mode selection");
      await click("Verify & Export");
      const full = calls.find(c => c.cmd === "export_backup").args;
      check(!("passphrase" in full) && full.options.omit_passwords === false &&
        ["keys","defaults","manual","preferences","known_hosts","keepalive"].every(k=>full.options[k]),"encrypted full export");
      await click("Done");
      await click("Backup & Restore");
      await click("Export Backup");
      await click("Customize");
      const toggles = document.querySelectorAll(".modal [role=switch]");
      check(toggles.length === 7 && [...toggles].every(t=>t.checked),"all enabled by default");
      toggles[0].click();
      await pause();
      await click("Reset all");
      check(toggles[0].checked,"reset restores passwords");
      document.querySelector(".modal [name=keys]").click();
      document.querySelector(".modal [name=defaults]").click();
      await pause();
      await click("Done editing");
      check(!password() && document.querySelectorAll(".export-row").length === 3,"custom backup overview");
      await click("Verify & Export");
      check(calls.some(c => c.cmd === "export_backup" && !c.args.options.keys && !c.args.options.defaults &&
        c.args.options.manual && !("passphrase" in c.args)), "custom encrypted export");
      await click("Show recovery code");
      check(document.querySelector('.modal [aria-label="Recovery code"]').value === "generated-test-code", "generated code");
      await click("Done");
      await click("Keepalive & Security");
      await click("Backup & Restore");
      await click("Import Backup");
      const choose = async (name, data) => {
        const input = document.querySelector('.modal input[type=file]');
        const files = new DataTransfer();
        files.items.add(new File([data], name));
        input.files = files.files;
        input.dispatchEvent(new Event("change", {bubbles:true}));
        await pause();
        for (let i = 0; input.disabled && i < 16; i++) await pause();
      };
      await choose("old.sshk","SSH-KEEPER-1:example");
      check(!password(),"system unlock by default");
      await click("Preview Import");
      for (let i = 0; !password() && i < 16; i++) await pause();
      check(password()?.required,"older encrypted backup needs its original passphrase");
      await choose("new.sshk.json",'{"format":"SSH-KEEPER-PLAIN-1"}');
      check(!password(),"no passphrase for JSON");
      await click("Preview Import");
      for (let i = 0; !document.querySelector(".modal [name=passwords]") && i < 12; i++) await pause();
      check(!calls.some(c=>c.cmd==="import_backup"),"preview cannot write");
      const duplicates = document.querySelectorAll(".modal select[name^=duplicate-]");
      check(duplicates.length === 2 && [...duplicates].every(s => s.value === "local"), "keep local by default");
      for (const [i, value] of ["rename", "both"].entries()) {
        duplicates[i].value = value;
        duplicates[i].dispatchEvent(new Event("change", {bubbles:true}));
      }
      await pause();
      check(document.querySelector(".modal").textContent.includes("2 new · 1 existing"), "live duplicate counts");
      await click("Import & Sync");
      for (let i = 0; !calls.some(c => c.cmd === "import_backup") && i < 6; i++) await pause();
      check(calls.some(c => c.cmd === "import_backup" && c.args.passphrase === ""), "direct import");
      const choices = calls.find(c => c.cmd === "import_backup").args.options;
      check(choices.use_backup_alias.join() === "work" && choices.keep_both.join() === "spare", "alias choices");
      check(document.querySelector(".modal").textContent.includes("Config is read-only"), "partial success");
      await click("Retry Sync");
      check(calls.filter(c => c.cmd === "import_backup").length === 1, "no duplicate import");
      check(document.querySelector(".modal").textContent.includes("Synced 1 host"), "sync retry");
      await click("Done");
      await click("Backup & Restore");
      await click("Import Backup");
      await choose("new.sshk","SSH-KEEPER-1:local");
      await click("Preview Import");
      for (let i = 0; !document.querySelector(".modal [name=passwords]") && i < 16; i++) await pause();
      check(calls.some(c=>c.cmd==="preview_backup" && c.args.passphrase==="generated-test-code"), "local unlock");
      await click("Cancel");
      await click("Backup & Restore");
      const advanced=document.querySelector(".advanced-ssh-config");
      check(!advanced.open, "collapsed advanced config");
      advanced.querySelector("summary").click();
      await click("Import SSH Config");
      check(document.querySelector(".modal").textContent.includes("Added 2 hosts"), "local import");
    }
    document.body.dataset.result = "pass";
  } catch(e) { document.body.dataset.result = e.message; }
});
JS
for run in android:320 android:360 android:412 desktop:1080; do
  echo "$run"
  "${CHROME:-google-chrome}" --headless --disable-gpu --disable-background-networking \
    --user-data-dir="$tmp/profile" --allow-file-access-from-files --window-size="${run#*:},780" \
    --virtual-time-budget=14000 --dump-dom "file://$tmp/${run%:*}/index.html" >"$tmp/render.html"
  grep -o '<body[^>]*>' "$tmp/render.html"
  grep -q 'data-result="pass"' "$tmp/render.html"
done
