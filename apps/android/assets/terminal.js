const options = new URLSearchParams(location.search);
document.documentElement.dataset.theme = options.get("theme") === "light" ? "light" : "dark";
const styles = getComputedStyle(document.documentElement);
const color = name => styles.getPropertyValue(name).trim();
const term = new Terminal({
  cursorBlink: true, fontSize: Number(options.get("size")) || 13, scrollback: Number(options.get("buffer")) || 2000, allowProposedApi: false,
  theme: {
    background: color('--bg'), foreground: color('--text'), cursor: color('--primary'),
    cursorAccent: color('--bg'), selectionBackground: color('--nav-active-bg')
  },
  minimumContrastRatio: 4.5
});
const fit = new FitAddon.FitAddon();
term.loadAddon(fit);
term.open(document.getElementById('screen'));
// Replaying terminal control sequences may produce replies. Only forward
// input after the history has drained, before processing live data.
let live = false;
term.onData(text => { if (live) Keeper.send(text); });
function resize() {
  fit.fit();
  Keeper.resize(term.cols, term.rows);
}
window.addEventListener('resize', resize);
const bytes = encoded => Uint8Array.from(atob(encoded), c => c.charCodeAt(0));
window.restore = encoded => {
  if (encoded) term.write(bytes(encoded), () => { live = true; });
  else live = true;
};
window.receive = encoded => term.write(bytes(encoded));
window.keyboard = () => term.focus();
resize();
Keeper.loaded();
