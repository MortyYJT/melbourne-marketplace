import {h, clear} from '../dom.js';
import {session} from '../session.js';
import {openAuth} from './auth-dialog.js';
import {toast} from './toast.js';

const THEMES = [['system', 'Theme: match device'], ['light', 'Theme: light'], ['dark', 'Theme: dark']];

function currentTheme() {
  try { return localStorage.getItem('marketplace-theme') || 'system'; } catch { return 'system'; }
}

function setTheme(name) {
  try { name === 'system' ? localStorage.removeItem('marketplace-theme') : localStorage.setItem('marketplace-theme', name); } catch { /* storage blocked */ }
  if (name === 'system') delete document.documentElement.dataset.theme; else document.documentElement.dataset.theme = name;
}

export function mountHeader(root) {
  function draw() {
    const user = session.get();
    const theme = currentTheme();
    const next = THEMES[(THEMES.findIndex(([k]) => k === theme) + 1) % THEMES.length][0];
    clear(root).append(h('div', {class: 'container site-header__inner'},
      h('a', {class: 'brand', href: '#/'}, h('span', {class: 'brand__mark', 'aria-hidden': 'true'}, '◐'), 'Melbourne Marketplace'),
      h('nav', {class: 'site-nav', 'aria-label': 'Main'},
        h('a', {class: 'nav-about', href: 'about.html'}, 'About'),
        h('button', {class: 'btn btn--quiet icon-btn', type: 'button', 'aria-label': THEMES.find(([k]) => k === theme)[1] + '. Click to change.',
          title: THEMES.find(([k]) => k === theme)[1], onclick: () => { setTheme(next); draw(); }}, theme === 'dark' ? '☾' : theme === 'light' ? '☀' : '◑'),
        user
          ? [h('span', {class: 'btn btn--quiet account-chip', title: user.email}, user.name),
             h('button', {class: 'btn', type: 'button', onclick: async () => { await session.signOut(); toast('You’re signed out.'); }}, 'Sign out')]
          : h('button', {class: 'btn btn--primary', type: 'button', onclick: () => openAuth()}, 'Sign in'))));
  }
  draw();
  session.subscribe((_, reason) => {
    draw();
    if (reason === 'expired') toast('Your session ended. Please sign in again.');
  });
}
