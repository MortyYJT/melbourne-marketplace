// Project page: applies the active language to the static markup (English text in the HTML is the no-script fallback).
import {t, getLang, setLang, onLangChange} from './app/i18n/index.js';
import {initStatus} from './status.js';
import {PROJECT} from './app/project.js';

const nav = document.querySelector('header nav');
const seg = Object.assign(document.createElement('div'), {className: 'seg', role: 'group'});
const buttons = new Map();
for (const [code, label] of [['zh-CN', '中文'], ['en', 'EN']]) {
  const button = Object.assign(document.createElement('button'), {type: 'button', className: 'seg__btn', lang: code, textContent: label, onclick: () => setLang(code)});
  buttons.set(code, button);
  seg.append(button);
}
nav.append(seg);   // built once: a language switch only flips aria-pressed, so keyboard focus stays on the button

function apply() {
  for (const node of document.querySelectorAll('[data-i18n]')) node.textContent = t(node.dataset.i18n, PROJECT);
  for (const node of document.querySelectorAll('[data-i18n-aria]')) node.setAttribute('aria-label', t(node.dataset.i18nAria));
  document.title = t('title.about');
  document.querySelector('meta[name="description"]')?.setAttribute('content', t('about.meta'));
  seg.setAttribute('aria-label', t('lang.label'));
  for (const [code, button] of buttons) button.setAttribute('aria-pressed', String(getLang() === code));
}

apply();
const status = initStatus();
onLangChange(() => { apply(); status.redraw(); });
