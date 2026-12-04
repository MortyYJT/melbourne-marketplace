// Tiny i18n: one string table per language, no framework. Default is Chinese (owner decision 2026-12-04);
// the header toggle stores the choice in localStorage. ?lang=en|zh-CN overrides for one page view (screenshots).
import zh from './zh-CN.js';
import en from './en.js';

const TABLES = {'zh-CN': zh, en};
const KEY = 'marketplace-lang';
const listeners = new Set();

function initial() {
  try {
    const wanted = new URLSearchParams(location.search).get('lang') || localStorage.getItem(KEY);
    if (wanted && Object.hasOwn(TABLES, wanted)) return wanted;
  } catch { /* storage blocked: use the default */ }
  return 'zh-CN';
}

let lang = initial();
document.documentElement.lang = lang;

export const getLang = () => lang;
export const locale = () => (lang === 'en' ? 'en-AU' : 'zh-CN');

export function setLang(next) {
  if (!Object.hasOwn(TABLES, next) || next === lang) return;
  lang = next;
  try { localStorage.setItem(KEY, next); } catch { /* storage blocked: the choice lasts for this page view */ }
  document.documentElement.lang = next;
  for (const listener of listeners) listener(next);
}

export function onLangChange(listener) { listeners.add(listener); return () => listeners.delete(listener); }

/** Look up a string; {name} placeholders come from params. Falls back to English, then to the key. */
export function t(key, params) {
  const text = TABLES[lang][key] ?? en[key] ?? key;
  return params ? text.replace(/\{(\w+)\}/g, (_, name) => params[name] ?? '') : text;
}
