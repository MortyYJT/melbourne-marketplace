import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {samples, findSamples, areas, groups} from './showcase.js';
import {remaining, purchaseAction, comparison} from './market.js';

test('illustrative listings are isolated, locally illustrated and mapped to the v1 catalog', () => {
  assert.ok(samples.length >= 30 && samples.length <= 50);
  assert.equal(new Set(samples.map(s => s.listingId)).size, samples.length);
  assert.equal(new Set(samples.map(s => s.cover.url)).size, samples.length);
  assert.equal(new Set(samples.map(s => s.priceMode)).size, 3);
  for (const item of samples) {
    assert.match(item.listingId, /^sample-[a-z-]+$/);
    assert.ok(!item.sellerId);
    assert.ok(areas.some(a => a.id === item.suburbId));
    assert.ok(groups.some(g => g.id === item.categoryId && g.parentId));
    assert.equal(item.priceCents === 0, item.priceMode === 'FREE');
    for (const image of item.images) {
      assert.match(image.url, /^demo\/photos\/[a-z0-9-]+\.jpg$/);
      assert.equal(readFileSync(new URL('../' + image.url, import.meta.url)).readUInt16BE(0), 0xffd8);
    }
  }
});

test('search supports Chinese, English, parent categories, prices, radius and handover choices', () => {
  const find = query => findSamples(new URLSearchParams(query));
  const [bike] = find('q=自行车');
  assert.ok(find('q=BIKE').some(i => i.listingId === bike.listingId));
  const parent = groups.find(g => g.id === bike.categoryId).parentId;
  assert.ok(find('category=' + parent).some(i => i.listingId === bike.listingId));
  const free = find('maxPriceCents=0');
  assert.ok(free.length && free.every(i => i.priceMode === 'FREE'));
  const near = find('suburb=' + bike.suburbId + '&radiusMeters=1');
  assert.ok(near.length && near.every(i => i.distanceMeters === 0));
  const pickup = find('delivery=PICKUP&minPriceCents=100&sort=PRICE_ASC');
  assert.ok(pickup.length > 1 && pickup.every((item, i) => item.deliveryModes.includes('PICKUP')
    && item.priceCents >= (pickup[i - 1]?.priceCents ?? 100)));
  assert.equal(find('cursor=next').length, 0);
});

test('deadlines, mode-specific actions and comparison use the displayed amounts', () => {
  assert.equal(remaining(90061000, 0), '剩余 1 天 01:01:01');
  assert.equal(remaining(0, 1), '已到期，请刷新');
  assert.deepEqual(['FREE', 'NEGOTIABLE', 'FIXED'].map(purchaseAction), ['申请领取', '提交出价', '申请购买']);
  assert.equal(comparison(1030, 1000), '低于标价 A$0.30');
  assert.equal(comparison(1200, 1500), '高于标价 A$3');
  assert.equal(comparison(0, 0), '免费领取');
});
