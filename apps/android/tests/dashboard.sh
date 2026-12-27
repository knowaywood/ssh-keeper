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
  profile:{alias:i?"beta":"alpha", user, hostname:"192.0.2.1", port:22, notes:i?"work":"home",
    identity_file:i?"id_ed25519 · example":null,certificate_file:i?"cert.pub":null,remote_path:i?"/srv/project":null,proxy_jump:i?"relay@192.0.2.2:22":null},
  credential_key:user+"@192.0.2.1:22", credential_status:i?"paused":"saved",
  has_password:true, effective_keepalive:keep,
}));
let theme = "light";
const update = {installed:"0.1.15",latest:"0.1.16",phase:"idle",progress:0};
let sessions=[{id:"abc",address:"bob@192.0.2.1:22",number:0,status:"Connected"}];
let pinned=[], retry=null;
if (mobile) window.__TAURI_INTERNALS__ = {invoke:async (cmd,args) => {
  if (cmd === "get_dashboard") return {ready:true,theme,hosts,defaults:keep,pinned,retry,status:retry?"Session ended":null,
    update:{...update},sessions,appearance:2,font:12,shortcuts:9,previews:false,terminal_type:"xterm-256color",
    buffer:2000,groups:{[hosts[0].credential_key]:"Lab"},recent:[{account:hosts[0].credential_key,temporary:false}]};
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
      check(window.innerWidth === Number(location.hash.slice(1)), "test viewport");
      check(document.documentElement.lang === "en" && document.querySelector("h1").textContent === "Hosts","English dashboard");
      check(!/\p{Script=Han}/u.test(document.body.innerText),"English labels");
      check(cards().length === 2,"two accounts");
      check([...document.querySelectorAll("nav button")].map(b => b.textContent.trim()).join() ===
        "Hosts,Connections,Settings","main navigation");
      check(!document.querySelector(".back"),"no parent page above Hosts");
      check(window.dispatchEvent(new Event("keeper-back",{cancelable:true})),"root Back falls through to Android");
      for (const [mode, bg, surface, primary] of [
        ["light","rgb(244, 246, 251)","rgb(255, 255, 255)","rgb(37, 99, 235)"],
        ["dark","rgb(11, 17, 32)","rgb(17, 24, 39)","rgb(59, 130, 246)"]
      ]) {
        theme = mode;
        window.dispatchEvent(new Event("keeper-refresh"));
        await pause();
        const background = selector => getComputedStyle(document.querySelector(selector)).backgroundColor;
        check(document.documentElement.dataset.theme === mode && background("body") === bg, mode+" background");
        check(background(".host-card") === surface && background("nav") === surface, mode+" surface");
        check(background(".add-host") === primary, mode+" accent");
      }
      check(document.body.scrollWidth <= innerWidth,"horizontal overflow");
      check(calls.shift()?.action==="check_update","startup update check");
      const click = async label => {
        const button = [...document.querySelectorAll("button")].find(b=>b.textContent.trim()===label ||
          b.firstElementChild?.firstElementChild?.textContent===label);
        check(button && !button.disabled,label);
        button.click();
        await pause();
      };
      const tap = async selector => {
        const element = document.querySelector(selector);
        check(element,selector);
        element.click();
        await pause();
      };
      check(document.querySelector(".host-search input"),"persistent search");
      check(cards()[0].textContent.includes("Saved · Unverified") && cards()[0].textContent.includes("30s × 3"),"password and keepalive");
      check(["Key + cert","Autofill paused","Via relay@192.0.2.2:22","work","/srv/project"].every(
        text => cards()[1].textContent.includes(text)), "credential and route details");
      check(!cards()[1].querySelector(".probe"),"no direct test for jump host");
      await tap(".host-card .probe");
      check(document.querySelector(".probe").textContent.includes("7 ms") && calls.at(-1).alias === hosts[0].credential_key,"TCP");
      await tap(".host-tools .open-shell");
      check(calls.at(-1).action==="connect" && calls.at(-1).id===hosts[0].credential_key,"new terminal");
      await tap('[aria-label="View password for alpha"]');
      check(calls.at(-1).action==="reveal" && calls.at(-1).id===hosts[0].credential_key,"verify before reveal");
      await tap('[aria-label="Edit beta"]');
      check(calls.at(-1).action==="edit" && calls.at(-1).id===hosts[1].credential_key,"edit paused");
      await tap(".resume");
      check(calls.at(-1).action==="session" && calls.at(-1).id==="abc","resume from hosts");
      await tap('[aria-label="Host list options"]');
      await tap(".layout-toggle");
      check(!document.querySelector(".host-tools") && cards()[1].textContent.includes("Autofill paused") &&
        localStorage.getItem("host-layout")==="compact","compact");
      const cardStyle = card => {
        const frame = getComputedStyle(card);
        const title = getComputedStyle(card.querySelector(".alias"));
        const address = getComputedStyle(card.querySelector(".copy small"));
        return [frame.backgroundColor, frame.borderRadius, frame.borderColor, frame.padding,
          title.fontSize, title.fontWeight, address.fontFamily, address.fontSize].join("|");
      };
      const compactStyle = cardStyle(cards()[0]);
      await tap('[aria-label="Host list options"]');
      await tap(".layout-toggle");
      await tap(".backup");
      await click("Import Backup");
      check(calls.at(-1).action==="backup_import" && !document.querySelector("dialog"),"home import");
      await tap(".backup");
      await click("Export Backup");
      check(calls.at(-1).action==="backup_export" && !document.querySelector("dialog"),"home export");
      await tap('[role="switch"]');
      check(calls.at(-1).action==="set_keepalive" && calls.at(-1).id==="off","quick keepalive");
      await tap('[aria-label="Global keepalive settings"]');
      check(calls.at(-1).action==="keepalive","keepalive settings");
      check(!document.querySelector(".group") && !document.querySelector(".layout-toggle"), "no permanent group bar");
      await tap('[aria-label="Host list options"]');
      await tap(".group");
      check(cards().length===1 && cards()[0].textContent.includes("alice@"),"group filter");
      await tap(".add-host");
      check(calls.at(-1).action==="add" && calls.at(-1).id==="Lab","add to group");
      check(!window.dispatchEvent(new Event("keeper-back",{cancelable:true})), "back clears group");
      await pause();
      check(cards().length===2,"unfiltered");
      await tap('[aria-label="Actions for beta"]');
      await click("Pin to Top");
      check(calls.at(-1).action==="pin" && calls.at(-1).id===hosts[1].credential_key,"pin action");
      pinned=[hosts[1].credential_key];
      window.dispatchEvent(new Event("keeper-refresh"));
      await pause();
      check(cards()[0].querySelector('[aria-label="Pinned"]') && cards()[0].textContent.includes("bob@"),"pinned first");
      await tap(".more");
      await click("Unpin Host");
      check(calls.at(-1).action==="unpin","unpin action");
      pinned=[];
      window.dispatchEvent(new Event("keeper-refresh"));
      await pause();
      await tap('[aria-label="Host list options"]');
      await tap('[aria-label="Reverse sort"]');
      check(cards()[0].textContent.includes("bob@"),"descending alias");
      await tap('[aria-label="Host list options"]');
      await tap('[aria-label="Reverse sort"]');
      await tap(".more");
      await tap("dialog .probe");
      check(document.querySelector("dialog .probe").textContent.includes("7 ms") && calls.at(-1).alias === hosts[0].credential_key,"menu TCP");
      await click("Edit Host");
      check(calls.at(-1).action === "edit","edit");
      search("no such host");
      await pause();
      await click("Clear filters");
      check(cards().length===2,"clear filters");
      search("/srv/project");
      await pause();
      check(cards().length===1 && cards()[0].textContent.includes("bob@"),"search remote path");
      search("WORK");
      await pause();
      check(cards().length===1 && cards()[0].textContent.includes("bob@"),"search notes");
      await tap(".more");
      check(!document.querySelector(".probe"),"no TCP on jump target");
      check(document.querySelector("dialog").textContent.includes("id_ed25519") &&
        document.querySelector('[aria-label="Saved SSH key"]'), "imported key");
      await click("Forward SSH agent once");
      check(calls.at(-1).action === "agent","agent consent");
      await tap(".more");
      await click("Interactive login");
      check(calls.at(-1).action === "interactive","interactive authentication");
      await tap(".more");
      await click("Connect with password");
      check(calls.at(-1).action === "password","password override");
      await tap(".more");
      window.dispatchEvent(new Event("keeper-back",{cancelable:true}));
      await pause();
      check(!document.querySelector("dialog"), "close menu with Back");
      await tap(".connect");
      check(calls.at(-1).action==="connect" && calls.at(-1).id===hosts[1].credential_key,"connect target");
      check(!document.querySelector(".session"),"sessions moved out of hosts");
      await click("Connections");
      check(document.body.scrollWidth <= innerWidth,"session overflow");
      check([...document.querySelectorAll(".connections h2")].map(h => h.textContent).join() ===
        "Active sessions,Recent connections", "connection sections");
      check(cards().length === 2 && cards().every(c => cardStyle(c) === compactStyle), "shared host card styling");
      check(document.querySelector(".session .resume") && document.querySelector(".session .routed") &&
        document.querySelector(".session").textContent.includes("Connected"), "active jump session");
      check(document.querySelector(".recent .copy small").textContent === hosts[0].credential_key &&
        document.querySelector(".recent .host-tags").textContent.includes("30s × 3"), "recent host metadata");
      document.querySelector(".session .connect").click();
      check(calls.at(-1).action === "session" && calls.at(-1).id === "abc","resume");
      const disconnect = document.querySelector('.session [aria-label="Disconnect beta"]');
      check(disconnect && !document.querySelector(".recent .disconnect"), "only active sessions can disconnect");
      disconnect.scrollIntoView({block:"center"});
      await pause();
      const box = disconnect.getBoundingClientRect();
      const hit = document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2);
      check(box.width >= 44 && box.height >= 44 && hit.closest("button") === disconnect, "disconnect touch target");
      const before = calls.length;
      hit.dispatchEvent(new MouseEvent("click", {bubbles:true}));
      await pause();
      check(calls.length === before + 1 && calls.at(-1).action === "confirm_disconnect" &&
        calls.at(-1).id === "abc", "disconnect without opening terminal");
      check(!document.querySelector(".session .host-tags").textContent.includes("Connected"),"single status badge");
      sessions=[{...sessions[0],number:1},{...sessions[0],id:"xyz",number:2}];
      retry="old";
      window.dispatchEvent(new Event("keeper-refresh"));
      await pause();
      check(document.querySelector(".session").textContent.includes("#1"), "session number");
      await tap('[aria-label="Disconnect beta #2"]');
      check(calls.at(-1).id==="xyz","numbered session action");
      await click("Reconnect");
      check(calls.at(-1).action==="reconnect" && calls.at(-1).id==="old","retry by id");
      sessions=sessions.slice(0,1);
      retry=null;
      window.dispatchEvent(new Event("keeper-refresh"));
      await pause();
      await tap(".recent");
      check(calls.at(-1).id===hosts[0].credential_key,"reconnect");
      search("beta");
      await pause();
      check(cardStyle(document.querySelector(".match")) === compactStyle &&
        document.querySelector(".match .routed") && !document.querySelector(".recent"), "matching jump host");
      await tap(".match");
      check(calls.at(-1).action==="connect" && calls.at(-1).id===hosts[1].credential_key,"matching host starts new session");
      search("ssh temp@lab.test -p 2022");
      await pause();
      await click("Connect");
      check(calls.at(-1).action==="quick" && calls.at(-1).id==="ssh temp@lab.test -p 2022","quick connect");
      window.dispatchEvent(new Event("keeper-refresh"));
      await pause();
      check(document.querySelector(".session"),"sessions preserved");
      window.dispatchEvent(new Event("keeper-hosts"));
      await pause();
      check(cards().length === 1,"terminal Hosts returns to filtered list");
      await click("Settings");
      check([...document.querySelectorAll(".setting-group h2")].map(h => h.textContent).join() ===
        "General,Backup & configuration,Terminal,About","functional settings sections");
      const appearance = [...document.querySelectorAll("button.setting")].find(b => b.textContent.startsWith("Font size"));
      check(appearance?.textContent.includes("12 px"),"terminal font size summary");
      appearance.click();
      await pause();
      check(calls.at(-1).action==="font","terminal font size");
      const sections = [...document.querySelectorAll(".preferences details")];
      check(sections.length === 2 && sections.every(s=>!s.open),"collapsed transfers");
      for (const section of sections) section.querySelector("summary").click();
      await pause();
      check(document.body.scrollWidth <= innerWidth,"backup overflow");
      for (const [label,action] of [["Import Backup","backup_import"],["Export Backup","backup_export"],
        ["Import Config","config_import"],["Import folder with Includes","config_folder"],
        ["Read archived desktop config","config_archive"],["Export Config","config_export"]]) {
        await click(label);
        check(calls.at(-1).action===action,label);
      }
      const state = async phase => {
        update.phase=phase;
        window.dispatchEvent(new Event("keeper-refresh"));
        await pause();
      };
      await click("Hosts");
      await state("available");
      check(document.querySelector('nav [aria-label="Update available"]'),"update badge");
      await click("Settings");
      check(document.body.scrollWidth <= innerWidth,"settings overflow");
      await click("Download v0.1.16");
      check(calls.at(-1).action==="download_update","download");
      await state("downloading");
      await click("Cancel Download");
      check(calls.at(-1).action==="cancel_update","cancel");
      await state("ready");
      check(document.querySelector(".updates button").disabled,"protect sessions");
      sessions=[];
      await state("ready");
      await click("Install Update");
      check(calls.at(-1).action==="install_update","install");
      await state("check_failed");
      await click("Check for Updates");
      check(calls.at(-1).action==="check_update","retry");
      await click("Connections");
      check(!document.querySelector(".session"),"closed session removed");
      await click("Hosts");
      check(cards().length===1,"preserve filter across tabs");
      check(!document.querySelector(".resume"),"no stale resume");
      hosts[1].profile.alias="long-name-".repeat(26);
      hosts[1].profile.proxy_jump="relay-".repeat(40);
      hosts[1].profile.remote_path="/long-path".repeat(26);
      await state("current");
      check(document.body.scrollWidth <= innerWidth, "long host and route");
      sessions=[{id:"long",address:hosts[1].credential_key,status:"Authentication required"}];
      await state("current");
      await click("Connections");
      check(document.querySelector(".session .tag-blue") && document.body.scrollWidth <= innerWidth &&
        document.querySelector(".session").scrollWidth <= document.querySelector(".session").clientWidth,
        "long connection card");
      sessions=[];
      await click("Hosts");
      hosts.length = 0;
      await state("current");
      check(document.querySelector(".empty-hosts").textContent.includes("Import SSH Config"),"first host");
      await tap(".backup");
      check(document.querySelector("dialog button:disabled").textContent.includes("Export"),"empty export disabled");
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
          existing_keys:[],passwords:1,kept_passwords:0,keys:1,certificates:["lab"],defaults:[],kept_defaults:[],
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
      // File reads run outside Chrome's virtual clock. Poll the actual busy
      // state at short intervals so virtual time doesn't outrun the file read.
      const waitForFile = async () => {
        const input = document.querySelector('.modal input[type=file]');
        for (let i = 0; input.disabled && i < 1500; i++)
          await new Promise(resolve => setTimeout(resolve, 4));
        check(!input.disabled, "backup file read timed out");
      };
      const choose = async (name, data) => {
        const input = document.querySelector('.modal input[type=file]');
        const files = new DataTransfer();
        files.items.add(new File([data], name));
        input.files = files.files;
        input.dispatchEvent(new Event("change", {bubbles:true}));
        await pause();
        await waitForFile();
      };
      await choose("old.sshk","SSH-KEEPER-1:example");
      check(!password(),"system unlock by default");
      await click("Preview Import");
      await waitForFile();
      for (let i = 0; !password() && i < 100; i++) await pause();
      check(password()?.required,"older encrypted backup needs its original passphrase");
      await choose("new.sshk.json",'{"format":"SSH-KEEPER-PLAIN-1"}');
      check(!password(),"no passphrase for JSON");
      await click("Preview Import");
      await waitForFile();
      for (let i = 0; !document.querySelector(".modal [name=passwords]") && i < 100; i++) await pause();
      check(!calls.some(c=>c.cmd==="import_backup"),"preview cannot write");
      check(document.querySelector(".modal").textContent.includes("Includes SSH certificates for lab."), "certificate preview");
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
      await waitForFile();
      for (let i = 0; !document.querySelector(".modal [name=passwords]") && i < 100; i++) await pause();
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
  if (mobile) parent.postMessage(document.body.dataset.result, "*");
});
JS
for run in android:320 android:360 android:412 desktop:1080; do
  echo "$run"
  url="file://$tmp/${run%:*}/index.html"
  if [[ $run == android:* ]]; then
    # Desktop Chrome may clamp its window to 500px. Give the WebView an exact viewport.
    cat >"$tmp/frame.html" <<HTML
<body><script>onmessage = e => document.body.dataset.result = e.data;</script>
<iframe width="${run#*:}" height="780" src="$url#${run#*:}"></iframe>
HTML
    url="file://$tmp/frame.html"
  fi
  "${CHROME:-google-chrome}" --headless --disable-gpu --disable-background-networking \
    --user-data-dir="$tmp/profile" --allow-file-access-from-files --window-size="${run#*:},780" \
    --virtual-time-budget=60000 --dump-dom "$url" >"$tmp/render.html"
  grep -o '<body[^>]*>' "$tmp/render.html"
  grep -q 'data-result="pass"' "$tmp/render.html"
done
