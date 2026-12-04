// Repeats a refresh while a view is on screen. Pauses in hidden tabs, refreshes straight away when the tab
// returns, and slows down after failures so a struggling server is not hammered. Stop it when the view closes.
export function poller(refresh, {intervalMs = 8000, maxMs = 60000, onState = () => {}} = {}) {
  let timer = null, delay = intervalMs, stopped = false, running = false, again = false;

  async function tick() {
    if (stopped) return;
    if (running) { again = true; return; }   // an action happened while a refresh was in flight: run once more after it
    running = true;
    try { await refresh(); delay = intervalMs; onState({paused: false, failed: false, at: Date.now()}); }
    catch { delay = Math.min(delay * 2, maxMs); onState({paused: false, failed: true, at: Date.now()}); }
    finally { running = false; if (again) { again = false; tick(); } else plan(); }
  }

  function plan() {
    clearTimeout(timer);
    if (stopped) return;
    if (document.hidden) { onState({paused: true, failed: false, at: Date.now()}); return; }
    timer = setTimeout(tick, delay);
  }

  const onVisible = () => { if (!document.hidden) { clearTimeout(timer); tick(); } else plan(); };
  document.addEventListener('visibilitychange', onVisible);
  plan();
  return {
    now: tick,
    stop() { stopped = true; clearTimeout(timer); document.removeEventListener('visibilitychange', onVisible); }
  };
}
