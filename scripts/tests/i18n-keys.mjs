// Both string tables must have the same keys, and every literal t('key') in web/ must exist.
// Usage: node scripts/tests/i18n-keys.mjs
import assert from 'node:assert/strict';
import {readdirSync, readFileSync, statSync} from 'node:fs';
import {join} from 'node:path';
import zh from '../../web/app/i18n/zh-CN.js';
import en from '../../web/app/i18n/en.js';

const missingInEn = Object.keys(zh).filter(k => !(k in en));
const missingInZh = Object.keys(en).filter(k => !(k in zh));
assert.deepEqual(missingInEn, [], 'keys missing in en.js');
assert.deepEqual(missingInZh, [], 'keys missing in zh-CN.js');

const files = [];
(function walk(dir) { for (const name of readdirSync(dir)) { const path = join(dir, name); statSync(path).isDirectory() ? walk(path) : /\.(js|html)$/.test(name) && files.push(path); } })('web');
const used = new Set();
for (const file of files) {
  const text = readFileSync(file, 'utf8');
  for (const m of text.matchAll(/\bt\(\s*'([\w.]+)'/g)) used.add(m[1]);
  for (const m of text.matchAll(/data-i18n(?:-aria)?="([\w.]+)"/g)) used.add(m[1]);
}
// Dynamic keys are built from these families; each member must exist.
const families = {'status.': ['AVAILABLE', 'RESERVED', 'SOLD', 'DRAFT', 'OFFLINE'], 'cond.': ['NEW', 'LIKE_NEW', 'GOOD', 'FAIR', 'POOR'],
  'cat.': ['furniture', 'electronics', 'clothing', 'books', 'sports', 'home', 'kids', 'other'], 'sort.': ['NEWEST', 'PRICE_ASC', 'PRICE_DESC'],
  'offerStatus.': ['OPEN', 'ACCEPTED', 'REJECTED', 'WITHDRAWN', 'EXPIRED'], 'tradeStatus.': ['RESERVED', 'PAID_SIMULATED', 'COMPLETED', 'CANCELLED'],
  'about.state.': ['UP', 'DOWN', 'Unknown', 'Unreachable'], 'theme.': ['system', 'light', 'dark']};
for (const [prefix, names] of Object.entries(families)) for (const n of names) used.add(prefix + n);
for (const st of ['OPEN', 'REJECTED', 'WITHDRAWN', 'EXPIRED', 'ACCEPTED']) { used.add(`offer.${st}.title`); used.add(`offer.${st}.text`); }
for (const st of ['RESERVED', 'PAID_SIMULATED', 'COMPLETED', 'CANCELLED']) { used.add(`trade.${st}.title`); used.add(`trade.${st}.text`); }
for (const code of ['OFFER_ALREADY_OPEN', 'LISTING_LOCKED', 'LISTING_SOLD', 'UNAUTHENTICATED', 'RATE_LIMITED', 'PAYMENT_DEADLINE_PASSED', 'STATE_CONFLICT', 'VERSION_CONFLICT']) used.add(`err.${code}`);
const unknown = [...used].filter(k => !(k in zh));
assert.deepEqual(unknown, [], 'keys used in code but missing from the tables');
const unused = Object.keys(zh).filter(k => !used.has(k));
console.log(`PASS i18n: ${Object.keys(zh).length} keys in both tables; ${used.size} referenced` + (unused.length ? `; unreferenced: ${unused.join(', ')}` : ''));
