// Project page: applies the active language to the static markup (English text in the HTML is the no-script fallback).
import {t, getLang, setLang, onLangChange} from './app/i18n/index.js';
import {initStatus} from './status.js';
import {PROJECT} from './app/project.js';

function apply() {
  for (const node of document.querySelectorAll('[data-i18n]')) node.textContent = t(node.dataset.i18n, PROJECT);
  for (const node of document.querySelectorAll('[data-i18n-aria]')) node.setAttribute('aria-label', t(node.dataset.i18nAria));
  document.title = t('title.about');
  const nav = document.querySelector('header nav');
  nav.querySelector('.seg')?.remove();
  const option = (code, label) => Object.assign(document.createElement('button'), {type: 'button', className: 'seg__btn', lang: code, textContent: label, onclick: () => setLang(code)});
  const seg = Object.assign(document.createElement('div'), {className: 'seg', role: 'group'});
  seg.setAttribute('aria-label', t('lang.label'));
  for (const [code, label] of [['zh-CN', '中文'], ['en', 'EN']]) {
    const button = option(code, label);
    button.setAttribute('aria-pressed', String(getLang() === code));
    seg.append(button);
  }
  nav.append(seg);
}

apply();
const status = initStatus();
onLangChange(() => { apply(); status.redraw(); });
