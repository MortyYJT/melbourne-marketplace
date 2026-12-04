// Money, labels and times. Everything that reaches the screen goes through t() and the active locale.
import {t, locale} from './i18n/index.js';

/** Australian dollars with an explicit "A$" in both languages: A$120 for whole dollars, A$12.50 otherwise. */
export function money(cents) {
  const whole = cents % 100 === 0;
  return 'A$' + new Intl.NumberFormat(locale(), {minimumFractionDigits: whole ? 0 : 2, maximumFractionDigits: 2}).format(cents / 100);
}

export const CONDITION_KEYS = ['NEW', 'LIKE_NEW', 'GOOD', 'FAIR', 'POOR'];
export const conditions = () => CONDITION_KEYS.map(key => [key, t(`cond.${key}`)]);
export const conditionLabel = key => (CONDITION_KEYS.includes(key) ? t(`cond.${key}`) : key);

export const statusLabel = status => t(['AVAILABLE', 'RESERVED', 'SOLD', 'DRAFT', 'OFFLINE'].includes(status) ? `status.${status}` : 'status.unknown');

/** "刚刚", "昨天", "3天前" (or "just now", "yesterday", "3 days ago"), then a date. */
export function timeAgo(iso, now = Date.now()) {
  const ms = now - Date.parse(iso);
  if (!Number.isFinite(ms)) return '';
  const relative = new Intl.RelativeTimeFormat(locale(), {numeric: 'auto'});
  const days = Math.floor(ms / 86_400_000);
  if (days < 1) {
    const hours = Math.floor(ms / 3_600_000);
    return hours < 1 ? t('time.now') : relative.format(-hours, 'hour');
  }
  if (days < 14) return relative.format(-days, 'day');
  return new Date(iso).toLocaleDateString(locale(), {day: 'numeric', month: 'short', year: 'numeric'});
}

export const clock = (at = Date.now()) => new Date(at).toLocaleTimeString(locale(), {hour: 'numeric', minute: '2-digit', second: '2-digit'});
export const dateTime = iso => new Date(iso).toLocaleString(locale(), {day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit'});

/** Whole dollars or dollars and cents, as typed in a form, to cents. Throws a plain-language message. */
export function toCents(text) {
  const clean = String(text).trim().replace(/^(A?\$)/, '').replace(/,/g, '');
  if (!/^\d+(\.\d{1,2})?$/.test(clean)) throw new Error(t('err.amount'));
  const [whole, fraction = ''] = clean.split('.');
  const cents = Number(whole) * 100 + Number(fraction.padEnd(2, '0'));
  if (!Number.isSafeInteger(cents) || cents > 99_999_999) throw new Error(t('err.amountLarge'));
  return cents;
}
