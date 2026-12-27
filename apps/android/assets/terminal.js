const options = new URLSearchParams(location.search);
const styles = getComputedStyle(document.documentElement);
const color = name => styles.getPropertyValue(name).trim();
const term = new Terminal({
  fontFamily: "monospace",
  fontSize: Number(options.get("size")) || 12,
  lineHeight: 1.16,
  cursorBlink: true,
  cursorInactiveStyle: "outline",
  scrollback: Number(options.get("buffer")) || 2000,
  theme: {
    background: color('--paper'), foreground: color('--ink'), cursor: color('--caret'),
    cursorAccent: color('--paper'), selectionBackground: "#528bf560",
    black: color('--paper'), red: "#ff818d", green: "#58d9a5", yellow: "#f6c776",
    blue: "#80b4ff", magenta: "#c8a1ff", cyan: "#61d6eb", white: "#d6e2f2",
    brightBlack: "#8594ab", brightRed: "#ff9da5", brightGreen: "#83ebbe", brightYellow: "#ffdc93",
    brightBlue: "#a0ccff", brightMagenta: "#dfb5ff", brightCyan: "#90eeff", brightWhite: "#ffffff"
  },
  minimumContrastRatio: 4.5
});
const fit = new FitAddon.FitAddon();
term.loadAddon(fit);
term.open(document.getElementById('screen'));
// xterm positions both IME elements at the cursor. At the right edge, keep
// them together inside the grid so the WebView won't pan the whole terminal.
const preedit = term.element.querySelector('.composition-view');
if (preedit) {
  const positionPreedit = () => {
    if (!preedit.classList.contains('active')) return;
    const left = parseFloat(preedit.style.left) || 0;
    const shift = Math.min(0, preedit.parentElement.clientWidth - left - preedit.offsetWidth);
    preedit.style.marginLeft = term.textarea.style.marginLeft = Math.floor(shift) + 'px';
    preedit.scrollLeft = preedit.scrollWidth;
  };
  term.textarea.addEventListener('compositionupdate', positionPreedit);
  term.textarea.addEventListener('compositionend', () => {
    preedit.style.marginLeft = term.textarea.style.marginLeft = '';
  });
  term.onRender(positionPreedit);
}
// Replaying terminal control sequences may produce replies. Only forward
// input after the history has drained, before processing live data.
let live = false;
// xterm 5.5 reads the textarea on the next tick after compositionend. A
// keyless insertText in the same tick is already part of that read. Let the
// browser edit the textarea but don't also forward it as a separate key.
let pendingCommit = false;
term.textarea.addEventListener('compositionend', event => {
  pendingCommit = !!event.data;
  setTimeout(() => { pendingCommit = false; }, 0);
});
term.textarea.addEventListener('compositionstart', () => { pendingCommit = false; });
// Android's 229 keydown identifies an IME, not a particular key. xterm 5.5
// guesses the edit from a delayed textarea diff, which can run before the
// edit arrives. Let xterm use its keyless input and composition handlers.
term.element.addEventListener('keydown', event => {
  if (event.target === term.textarea && event.keyCode === 229) event.stopPropagation();
}, true);
const isImeDelete = event => event.inputType === 'deleteContentBackward' &&
  !event.isComposing && !preedit?.classList.contains('active');
term.textarea.addEventListener('beforeinput', event => {
  // A recalled shell command isn't in the textarea. With nothing left to
  // delete, WebView can deliver only beforeinput and no subsequent input.
  if (isImeDelete(event) && !term.textarea.value) {
    event.preventDefault();
    term.input('\x7f');
  }
});
term.textarea.addEventListener('input', event => {
  if (isImeDelete(event) && !pendingCommit) term.input('\x7f');
});
term.element.addEventListener('input', event => {
  if (pendingCommit && event.target === term.textarea && !event.isComposing &&
      event.inputType === 'insertText' && event.data && term.textarea.value.endsWith(event.data)) {
    event.stopPropagation();
  }
}, true);
term.onData(text => {
  pendingCommit = false;
  if (live) Keeper.send(text);
});
const latest = document.getElementById('latest');
function updateScrollButton() {
  const buffer = term.buffer.active;
  latest.hidden = buffer.type !== 'normal' || buffer.viewportY >= buffer.baseY;
}
term.onScroll(updateScrollButton);
term.buffer.onBufferChange(updateScrollButton);
latest.addEventListener('mousedown', event => event.preventDefault());
latest.addEventListener('click', () => term.scrollToBottom());
function resize() {
  fit.fit();
  updateScrollButton();
  Keeper.resize(term.cols, term.rows);
}
window.addEventListener('resize', resize);
const fontIndicator = document.getElementById('font-indicator');
let hideFont;
window.setTerminalFont = size => {
  if (size !== term.options.fontSize) {
    term.options.fontSize = size;
    resize();
  }
  fontIndicator.textContent = size + ' px · ' + term.cols + ' × ' + term.rows;
  fontIndicator.hidden = false;
  clearTimeout(hideFont);
  hideFont = setTimeout(() => { fontIndicator.hidden = true; }, 850);
};
const bytes = encoded => Uint8Array.from(atob(encoded), c => c.charCodeAt(0));
window.restore = encoded => {
  if (encoded) term.write(bytes(encoded), () => { live = true; });
  else live = true;
};
window.receive = encoded => term.write(bytes(encoded));
window.keyboard = () => term.focus();
window.insertText = encoded => {
  if (live) term.paste(new TextDecoder().decode(bytes(encoded)));
};
window.clearSelection = () => term.clearSelection();
term.element.addEventListener('paste', event => {
  const text = event.clipboardData?.getData('text/plain');
  if (text && (text.length > 65536 || /[\x00-\x1f\x7f-\x9f]/.test(text))) {
    event.preventDefault();
    event.stopPropagation();
    Keeper.reviewPaste(text);
  }
}, true);
terminalGestures(term);
resize();
Keeper.loaded();
