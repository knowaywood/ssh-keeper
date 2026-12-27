#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../../.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
unzip -q target/android/ssh-keeper-android.apk 'assets/*' -d "$tmp"
sed -i '/<script src="xterm/i<script src="test.js"></script>' "$tmp/assets/terminal.html"
cat >"$tmp/assets/test.js" <<'JS'
const replies = [];
let selected, reviewed;
function testTouch() {
  const el = term.element;
  const rect = el.querySelector('.xterm-screen').getBoundingClientRect();
  // The DOM renderer recreates text spans as the selection changes.
  if (!document.elementFromPoint(rect.left + 4, rect.top + 4)?.classList.contains('xterm-rows')) return;
  const touch = (type, ...xs) => el.dispatchEvent(new TouchEvent(type, {
    bubbles: true, cancelable: true, touches: xs.map((x, identifier) =>
      new Touch({identifier,target:el,clientX:rect.left+x*rect.width/term.cols,clientY:rect.top+4}))
  }));
  touch('touchstart', 1.5);
  setTimeout(() => {
    if (term.getSelection() !== '你好') return;
    touch('touchmove', 3.5);
    touch('touchend');
    if (selected !== '你好') return;
    clearSelection();
    const cols = term.cols;
    const rendered = () => getComputedStyle(el.querySelector('.xterm-rows span')).fontSize;
    const indicator = document.getElementById('font-indicator');
    function checkFont(size) {
      window.setTerminalFont(size);
      const grid = el.querySelector('.xterm-screen').getBoundingClientRect();
      return rendered() === size + 'px' && !indicator.hidden &&
        indicator.textContent === size + ' px · ' + term.cols + ' × ' + term.rows &&
        document.body.dataset.size === term.cols + 'x' + term.rows &&
        grid.right <= document.getElementById('screen').getBoundingClientRect().right &&
        grid.bottom <= innerHeight;
    }
    if (!checkFont(40) || term.cols >= cols) return;
    if (!checkFont(6) || term.cols < 80) return;
    const sixPxCols = term.cols;
    if (!checkFont(4) || term.cols <= sixPxCols) return;
    if (!checkFont(5) || !checkFont(12) || !checkFont(15) || term.cols !== cols) return;
    const clipboardData = new DataTransfer();
    clipboardData.setData('text/plain', 'one\ntwo');
    term.textarea.dispatchEvent(new ClipboardEvent('paste', {clipboardData, bubbles:true, cancelable:true}));
    if (reviewed !== 'one\ntwo' || replies.join('') !== 'a') return;
    term.write('line\r\n'.repeat(term.rows + 8), () => {
      const jump = document.getElementById('latest');
      term.scrollLines(-4);
      if (jump.hidden) return;
      jump.click();
      const buffer = term.buffer.active;
      if (jump.hidden && buffer.viewportY === buffer.baseY && replies.join('') === 'a')
        term.write('x'.repeat(term.cols - 2), testComposition);
    });
  }, 500);
}
function testComposition() {
  const input = term.textarea;
  const compose = (type, data) => input.dispatchEvent(new CompositionEvent(type, { data, bubbles: true }));
  const insert = data => {
    input.value += data;
    input.dispatchEvent(new InputEvent('input', { data, inputType: 'insertText', bubbles: true, composed: true }));
  };
  keyboard();
  input.value = '';
  compose('compositionstart', '');
  compose('compositionupdate', 'zhongwen');
  input.value = 'zhongwen';
  input.dispatchEvent(new InputEvent('input', {
    inputType: 'deleteContentBackward', bubbles: true, isComposing: true
  }));
  const screen = document.getElementById('screen').getBoundingClientRect();
  const preedit = document.querySelector('.composition-view').getBoundingClientRect();
  if (!preedit.width || preedit.right > screen.right || preedit.left < screen.left ||
      input.getBoundingClientRect().right > screen.right || replies.join('') !== 'a') return;
  compose('compositionupdate', '中文');
  input.value = '中文';
  compose('compositionend', '中文');
  insert('ABC');
  setTimeout(() => {
    insert('!');
    if (replies.join('') !== 'a中文ABC!' || input.style.marginLeft) return;
    const ime = type => input.dispatchEvent(new KeyboardEvent(type, {
      key: 'Unidentified', keyCode: 229, bubbles: true
    }));
    const backspace = type => input.dispatchEvent(new InputEvent(type, {
      inputType: 'deleteContentBackward', bubbles: true, cancelable: type === 'beforeinput'
    }));
    // The IME can deliver text well after its keydown.
    ime('keydown');
    setTimeout(() => {
      insert('abc');
      ime('keyup');
      // Input without keydown, then a normal IME deletion with both events.
      input.value = input.value.slice(0, -1);
      backspace('input');
      ime('keydown');
      if (!backspace('beforeinput')) return;
      input.value = input.value.slice(0, -1);
      backspace('input');
      ime('keyup');
      // After recalling history the textarea may be empty.
      input.value = '';
      ime('keydown');
      backspace('beforeinput');
      ime('keyup');
      setTimeout(() => {
        if (replies.join('') === 'a中文ABC!abc\x7f\x7f\x7f')
          document.body.dataset.passed = 'true';
      }, 50);
    }, 50);
  }, 50);
}
window.Keeper = {
  selection(text) { selected = text; },
  reviewPaste(text) { reviewed = text; },
  resize(w, h) { document.body.dataset.size = w + 'x' + h; },
  send(t) { replies.push(t); },
  loaded() {
    // Desktop Chrome may impose a minimum window width above a phone's.
    const width = Number(new URLSearchParams(location.search).get("width"));
    document.getElementById('screen').style.right = (Math.max(0, innerWidth - width) + 4) + 'px';
    window.dispatchEvent(new Event('resize'));
    restore(btoa('\x1b[6n'));
    receive('5L2g5aW9');
    setTimeout(() => {
      term.input('a');
      const line = term.buffer.active.getLine(0).translateToString(true);
      const { background, foreground, cursor } = term.options.theme;
      const surfaces = [document.documentElement, document.body, document.querySelector('.xterm-viewport')];
      const jump = document.getElementById('latest');
      const grid = document.querySelector('.xterm-screen').getBoundingClientRect();
      if (line !== '你好' || replies.join('') !== 'a' || !jump.hidden || term.options.fontSize !== 15 ||
          term.options.fontFamily !== "monospace" || term.options.scrollback !== 1000 || background !== "#000000" ||
          surfaces.some(el => getComputedStyle(el).backgroundColor !== 'rgb(0, 0, 0)') ||
          foreground !== "#d6e2f2" || cursor !== "#80e6cb" ||
          grid.left < 1 || grid.right > width || grid.bottom > innerHeight || !grid.height) return;
      testTouch();
    }, 500);
  }
};
JS
for theme in default light; do
  query=""
  if [ "$theme" = light ]; then query="&theme=light"; fi
  for size in 360,648 740,216; do
    echo "$theme $size"
    "${CHROME:-google-chrome}" --headless --disable-gpu --disable-background-networking \
      --window-size="$size" \
      --user-data-dir="$tmp/profile" --virtual-time-budget=2000 --dump-dom \
      "file://$tmp/assets/terminal.html?size=15&buffer=1000&width=${size%,*}$query" >"$tmp/render.html"
    grep -o '<body[^>]*>' "$tmp/render.html"
    grep -q 'data-passed="true"' "$tmp/render.html"
  done
done
