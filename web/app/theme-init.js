// Classic (non-module) script loaded in <head> so the saved theme and language apply before first paint.
(() => {
  try {
    const query = new URLSearchParams(location.search);
    const wanted = query.get('theme') || localStorage.getItem('marketplace-theme');
    if (wanted === 'light' || wanted === 'dark') document.documentElement.dataset.theme = wanted;
    const lang = query.get('lang') || localStorage.getItem('marketplace-lang');
    document.documentElement.lang = lang === 'en' ? 'en' : 'zh-CN';
  } catch { /* storage blocked: follow the system theme, default language */ }
})();
