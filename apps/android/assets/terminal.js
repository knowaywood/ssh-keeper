const term = new Terminal({
  cursorBlink: true, fontSize: 13, scrollback: 2000, allowProposedApi: false,
  theme: {background: '#0b1220', foreground: '#e2e8f0', cursor: '#5eead4'}
});
const fit = new FitAddon.FitAddon();
term.loadAddon(fit);
term.open(document.getElementById('screen'));
term.onData(text => Keeper.send(text));
function resize() {
  fit.fit();
  Keeper.resize(term.cols, term.rows);
}
window.addEventListener('resize', resize);
window.receive = encoded => term.write(Uint8Array.from(atob(encoded), c => c.charCodeAt(0)));
window.keyboard = () => term.focus();
resize();
Keeper.loaded();
