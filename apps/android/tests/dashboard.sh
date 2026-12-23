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
    }
    document.body.dataset.result = "pass";
  } catch(e) { document.body.dataset.result = e.message; }
});
JS
for run in android:320 android:360 android:412 desktop:1080; do
  echo "$run"
  "${CHROME:-google-chrome}" --headless --disable-gpu --disable-background-networking \
    --user-data-dir="$tmp/profile" --allow-file-access-from-files --window-size="${run#*:},780" \
    --virtual-time-budget=4000 --dump-dom "file://$tmp/${run%:*}/index.html" >"$tmp/render.html"
  grep -o '<body[^>]*>' "$tmp/render.html"
  grep -q 'data-result="pass"' "$tmp/render.html"
done
