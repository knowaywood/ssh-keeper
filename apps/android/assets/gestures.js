// Android cancels this gesture when a second finger starts a pinch.
function terminalGestures(term) {
  const screen = term.element;
  const grid = screen.querySelector('.xterm-screen');
  let start, timer, anchor;
  const clamp = (n, max) => Math.max(0, Math.min(n, max));
  const consume = event => {
    if (event.cancelable) event.preventDefault();
    event.stopPropagation();
  };
  const listen = (type, fn) => screen.addEventListener(type, fn, {capture: true, passive: false});

  // Coordinates and selection lengths are terminal cells, not UTF-16 offsets.
  function cell(touch, word) {
    const rect = grid.getBoundingClientRect();
    const buffer = term.buffer.active;
    const row = buffer.viewportY + clamp(Math.floor((touch.clientY - rect.top) * term.rows / rect.height), term.rows - 1);
    const line = buffer.getLine(row);
    let x = clamp(Math.floor((touch.clientX - rect.left) * term.cols / rect.width), term.cols - 1);
    if (line?.getCell(x)?.getWidth() === 0 && x > 0) x--;
    let end = x + (line?.getCell(x)?.getWidth() || 1);
    const space = i => /^\s*$/.test(line.getCell(i).getChars()) && line.getCell(i).getWidth() !== 0;
    if (word && line && !space(x)) {
      while (x > 0 && !space(x - 1)) x--;
      while (end < term.cols && !space(end)) end++;
    }
    return [row * term.cols + x, row * term.cols + end];
  }
  function select([a, b]) {
    term.select(a % term.cols, Math.floor(a / term.cols), b - a);
  }
  listen('contextmenu', consume);
  listen('touchstart', event => {
    clearTimeout(timer);
    if (event.touches.length > 1) {
      consume(event);
      if (anchor) term.clearSelection();
      anchor = start = null;
      return;
    }
    start = event.touches[0];
    timer = setTimeout(() => {
      if (!start || screen.querySelector('.composition-view.active')) return;
      anchor = cell(start, false);
      select(cell(start, true));
    }, 450);
  });
  listen('touchmove', event => {
    const touch = event.touches[0];
    if (anchor) {
      consume(event);
      const [a, b] = cell(touch, false);
      select([Math.min(anchor[0], a), Math.max(anchor[1], b)]);
    } else if (start && Math.hypot(start.clientX - touch.clientX, start.clientY - touch.clientY) > 8) {
      clearTimeout(timer);
      start = null;
    }
  });
  function finish(event) {
    clearTimeout(timer);
    start = null;
    if (anchor) {
      consume(event);
      if (event.type === 'touchend') Keeper.selection(term.getSelection());
      else term.clearSelection();
    }
    anchor = null;
  }
  listen('touchend', finish);
  listen('touchcancel', finish);
  window.addEventListener('blur', () => { clearTimeout(timer); start = null; });
}
