const dollars = new Intl.NumberFormat('en-AU', {style: 'currency', currency: 'AUD', maximumFractionDigits: 0});
const dollarsAndCents = new Intl.NumberFormat('en-AU', {style: 'currency', currency: 'AUD'});
const relative = new Intl.RelativeTimeFormat('en-AU', {numeric: 'auto'});

/** $120 for whole dollars, $12.50 otherwise. */
export function money(cents) {
  return (cents % 100 === 0 ? dollars : dollarsAndCents).format(cents / 100);
}

export const CONDITIONS = [
  ['NEW', 'Brand new'], ['LIKE_NEW', 'Like new'], ['GOOD', 'Good'], ['FAIR', 'Fair'], ['POOR', 'Well used']
];
export const conditionLabel = key => (CONDITIONS.find(([k]) => k === key) || [, key])[1];

export const statusLabel = status =>
  ({AVAILABLE: 'Available', RESERVED: 'Reserved', SOLD: 'Sold'})[status] || 'Not available';

/** "today", "yesterday", "3 days ago", then a date. */
export function timeAgo(iso, now = Date.now()) {
  const days = Math.floor((now - Date.parse(iso)) / 86_400_000);
  if (!Number.isFinite(days)) return '';
  if (days < 1) {
    const hours = Math.floor((now - Date.parse(iso)) / 3_600_000);
    return hours < 1 ? 'just now' : relative.format(-hours, 'hour');
  }
  if (days < 14) return relative.format(-days, 'day');
  return new Date(iso).toLocaleDateString('en-AU', {day: 'numeric', month: 'short', year: 'numeric'});
}

/** Whole dollars or dollars and cents, as typed in a form, to cents. Throws a plain-language message. */
export function toCents(text) {
  const clean = String(text).trim().replace(/^\$/, '').replace(/,/g, '');
  if (!/^\d+(\.\d{1,2})?$/.test(clean)) throw new Error('Enter an amount in dollars, like 25 or 25.50.');
  const [whole, fraction = ''] = clean.split('.');
  const cents = Number(whole) * 100 + Number(fraction.padEnd(2, '0'));
  if (!Number.isSafeInteger(cents) || cents > 99_999_999) throw new Error('That amount is too large.');
  return cents;
}
