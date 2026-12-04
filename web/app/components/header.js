import {h, clear} from '../dom.js';
import {session} from '../session.js';
import {t, getLang, setLang} from '../i18n/index.js';
import {openAuth} from './auth-dialog.js';
import {toast} from './toast.js';

const THEMES = ['system', 'light', 'dark'];

function currentTheme() {
  try { return localStorage.getItem('marketplace-theme') || 'system'; } catch { return 'system'; }
}

function setTheme(name) {
  try { name === 'system' ? localStorage.removeItem('marketplace-theme') : localStorage.setItem('marketplace-theme', name); } catch { /* storage blocked */ }
  if (name === 'system') delete document.documentElement.dataset.theme; else document.documentElement.dataset.theme = name;
}

function langToggle() {
  const option = (code, label) => h('button', {class: 'seg__btn', type: 'button', lang: code, 'data-fid': `lang-${code}`, 'aria-pressed': String(getLang() === code), onclick: () => setLang(code)}, label);
  return h('div', {class: 'seg', role: 'group', 'aria-label': t('lang.label')}, option('zh-CN', '中文'), option('en', 'EN'));
}

/** Account menu: a button that opens a short list of links. Closes on Escape, outside click, or choosing a link. */
function accountMenu(user) {
  const menu = h('div', {class: 'menu', id: 'account-menu', hidden: true},
    h('a', {href: '#/sell', role: 'menuitem'}, t('nav.sell')),
    h('a', {href: '#/mine', role: 'menuitem'}, t('nav.mine')),
    h('a', {href: '#/deals', role: 'menuitem'}, t('nav.deals')),
    h('button', {type: 'button', role: 'menuitem', onclick: async () => { close(); await session.signOut(); toast(t('toast.signedOut')); location.hash = '#/'; }}, t('nav.signOut')));
  const button = h('button', {class: 'btn btn--quiet account-btn', type: 'button', 'data-fid': 'account', 'aria-haspopup': 'menu', 'aria-expanded': 'false', 'aria-controls': 'account-menu', 'aria-label': `${t('nav.account')}: ${user.name}`,
    onclick: () => (menu.hidden ? open() : close())},
    h('span', {class: 'account-btn__initial', 'aria-hidden': 'true'}, [...user.name][0]?.toUpperCase() ?? '?'), h('span', {class: 'account-btn__name'}, user.name));
  const wrap = h('div', {class: 'menu-wrap'}, button, menu);
  const away = event => { if (!wrap.contains(event.target)) close(); };
  const keys = event => { if (event.key === 'Escape') { close(); button.focus(); } };
  function open() {
    menu.hidden = false; button.setAttribute('aria-expanded', 'true');
    document.addEventListener('pointerdown', away); document.addEventListener('keydown', keys);
    menu.querySelector('a')?.focus();
  }
  function close() {
    menu.hidden = true; button.setAttribute('aria-expanded', 'false');
    document.removeEventListener('pointerdown', away); document.removeEventListener('keydown', keys);
  }
  menu.addEventListener('click', event => { if (event.target.closest('a')) close(); });
  return wrap;
}

export function mountHeader(root) {
  function draw() {
    const focused = document.activeElement?.dataset?.fid;   // a redraw must not drop keyboard focus
    const user = session.get();
    const theme = currentTheme();
    const next = THEMES[(THEMES.indexOf(theme) + 1) % THEMES.length];
    const label = t(`theme.${theme}`);
    clear(root).append(h('div', {class: 'container site-header__inner'},
      h('a', {class: 'brand', href: '#/'}, h('span', {class: 'brand__mark', 'aria-hidden': 'true'}, 'M'),
        h('span', {class: 'brand__long'}, t('brand')), h('span', {class: 'brand__short'}, t('brand.short'))),
      h('nav', {class: 'site-nav', 'aria-label': t('nav.main')},
        h('a', {class: 'nav-about', href: 'about.html'}, t('nav.about')),
        user && h('a', {class: 'btn btn--primary nav-sell', href: '#/sell'}, t('nav.sell')),
        langToggle(),
        h('button', {class: 'btn btn--quiet icon-btn', type: 'button', 'data-fid': 'theme', 'aria-label': `${label}. ${t('theme.change')}`, title: label,
          onclick: () => { setTheme(next); draw(); }}, theme === 'dark' ? '☾' : theme === 'light' ? '☀' : '◑'),
        user ? accountMenu(user) : h('button', {class: 'btn btn--primary', type: 'button', 'data-fid': 'signin', onclick: () => openAuth()}, t('nav.signIn')))));
    if (focused) root.querySelector(`[data-fid="${focused}"]`)?.focus();
  }
  draw();
  session.subscribe((_, reason) => {
    if (reason === 'refreshed') return;
    draw();
    if (reason === 'expired') toast(t('toast.sessionEnded'));
  });
  return draw;
}
