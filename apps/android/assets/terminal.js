const term = new Terminal({
  cursorBlink: true, fontSize: Number(new URLSearchParams(location.search).get("size")) || 13, scrollback: 2000, allowProposedApi: false,
  theme: {background: '#0b1220', foreground: '#e2e8f0', cursor: '#5eead4'}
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
