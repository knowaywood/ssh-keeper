#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../../.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
unzip -q target/android/ssh-keeper-android.apk 'assets/*' -d "$tmp"
sed -i '/<script src="xterm/i<script src="test.js"></script>' "$tmp/assets/terminal.html"
cat >"$tmp/assets/test.js" <<'JS'
const replies = [];
window.Keeper = {
  resize(w, h) { document.body.dataset.size = w + 'x' + h; },
  send(t) { replies.push(t); },
  loaded() {
    restore(btoa('\x1b[6n'));
    receive('5L2g5aW9');
    setTimeout(() => {
      term.input('a');
      const line = term.buffer.active.getLine(0).translateToString(true);
      const light = new URLSearchParams(location.search).get("theme") === "light";
      const { background, foreground, cursor } = term.options.theme;
      if (line === '你好' && replies.join('') === 'a' && term.options.fontSize === 15 &&
          term.options.scrollback === 1000 && background === (light ? "#f4f6fb" : "#0b1120") &&
          foreground === (light ? "#0f172a" : "#f1f5f9") && cursor === (light ? "#2563eb" : "#3b82f6"))
        document.body.dataset.passed = 'true';
    }, 500);
  }
};
JS
for theme in dark light; do
  echo "$theme"
  "${CHROME:-google-chrome}" --headless --disable-gpu --disable-background-networking \
    --user-data-dir="$tmp/profile" --virtual-time-budget=2000 --dump-dom \
    "file://$tmp/assets/terminal.html?size=15&buffer=1000&theme=$theme" >"$tmp/render.html"
  grep -o '<body[^>]*>' "$tmp/render.html"
  grep -q 'data-passed="true"' "$tmp/render.html"
done
