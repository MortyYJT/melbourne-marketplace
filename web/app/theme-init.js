// Classic (non-module) script loaded in <head> so the saved theme applies before first paint.
(() => {
  try {
    const wanted = new URLSearchParams(location.search).get('theme') || localStorage.getItem('marketplace-theme');
    if (wanted === 'light' || wanted === 'dark') document.documentElement.dataset.theme = wanted;
  } catch { /* storage blocked: follow the system theme */ }
})();
