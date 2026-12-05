import {h, svg, clear, fill} from '../dom.js';
import {session} from '../session.js';
import {t, getLang, setLang} from '../i18n/index.js';
import {openAuth} from './auth-dialog.js';
import {toast} from './toast.js';

const THEMES = ['system', 'light', 'dark'];

/** The site mark (a price tag), drawn in the text colour so it follows the theme. Same shape as icons/favicon.svg. */
const TAG = 'M13.2 3H20a1 1 0 0 1 1 1v6.8a1.5 1.5 0 0 1-.44 1.06l-8.2 8.2a1.5 1.5 0 0 1-2.12 0l-6.3-6.3a1.5 1.5 0 0 1 0-2.12l8.2-8.2A1.5 1.5 0 0 1 13.2 3ZM16.5 9.4a1.9 1.9 0 1 0 0-3.8 1.9 1.9 0 0 0 0 3.8Z';
const mark = () => svg('svg', {class: 'brand__mark', viewBox: '0 0 24 24', width: 22, height: 22, fill: 'currentColor', 'aria-hidden': 'true', focusable: 'false'},
  svg('path', {d: TAG, 'fill-rule': 'evenodd'}));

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

/** Account menu: a disclosure button (aria-expanded) that reveals a short list of links. Closes on Escape, outside click, or choosing a link. */
function accountMenu(user) {
  const menu = h('div', {class: 'menu', id: 'account-menu', hidden: true, inert: true},
    h('a', {href: '#/sell'}, t('nav.sell')),
    h('a', {href: '#/mine'}, t('nav.mine')),
    h('a', {href: '#/deals'}, t('nav.deals')),
    h('button', {type: 'button', onclick: async () => { close(); await session.signOut(); toast(t('toast.signedOut')); location.hash = '#/'; }}, t('nav.signOut')));
  const button = h('button', {class: 'btn btn--quiet account-btn', type: 'button', 'data-fid': 'account', 'aria-expanded': 'false', 'aria-controls': 'account-menu', 'aria-label': `${t('nav.account')}: ${user.name}`,
    onclick: () => (menu.hidden ? open() : close())},
    h('span', {class: 'account-btn__initial', 'aria-hidden': 'true'}, [...user.name][0]?.toUpperCase() ?? '?'), h('span', {class: 'account-btn__name'}, user.name));
  const wrap = h('div', {class: 'menu-wrap'}, button, menu);
  const away = event => { if (!wrap.contains(event.target)) close(); };
  const keys = event => { if (event.key === 'Escape') { close(); button.focus(); } };
  function open() {
    menu.hidden = false; menu.inert = false; button.setAttribute('aria-expanded', 'true');
    document.addEventListener('pointerdown', away); document.addEventListener('keydown', keys);
    menu.querySelector('a')?.focus();
  }
  function close() {
    menu.hidden = true; menu.inert = true;   // inert at once: the fade-out keeps it drawn for a moment
    button.setAttribute('aria-expanded', 'false');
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
    fill(root, h('div', {class: 'container site-header__inner'},
      h('a', {class: 'brand', href: '#/'}, mark(),
        h('span', {class: 'brand__long'}, t('brand')), h('span', {class: 'brand__short'}, t('brand.short'))),
      h('nav', {class: 'site-nav', 'aria-label': t('nav.main')},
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
