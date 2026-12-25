import test from 'node:test';
import assert from 'node:assert/strict';
import {cents, dollars, publish, offer, accept, reserve, complete} from './market.js';

test('AUD is converted as decimal digits all the way to the contract limit', () => {
  for (const [input, expected] of [['0.01', 1], ['12.3', 1230], ['19.99', 1999], ['90071992547409.91', Number.MAX_SAFE_INTEGER]]) {
    assert.equal(cents(input), expected);
    assert.equal(cents(dollars(expected)), expected);
  }
  for (const invalid of ['', '-1', '1.001', '1e4', '90071992547409.92']) assert.throws(() => cents(invalid));
});

test('publish uses the created draft read version and preserves photo order', async () => {
  const calls = [];
  const post = async (path, body) => {
    calls.push([path, body]);
    return {listingId: 'item', contentVersion: 1, readVersion: 3};
  };
  const fields = {title: '灯', description: '可调节', categoryId: 'lights', suburbId: 'cbd',
    price: '9.05', appearance: 'NEW', functionStatus: 'WORKING', delivery: 'PICKUP'};
  await publish(post, fields, ['a', 'b']);
  assert.deepEqual(calls, [
    ['/listings', {title: '灯', description: '可调节', categoryId: 'lights', suburbId: 'cbd',
      priceMode: 'NEGOTIABLE', priceCents: 905, appearance: 'NEW', functionStatus: 'WORKING',
      deliveryModes: ['PICKUP'], photoIds: ['a', 'b']}],
    ['/listings/item/publish', {expectedReadVersion: 3}]
  ]);
});

test('offer, acceptance and completion use their own version and one explicit contact grant', () => {
  const listing = {contentVersion: 3, readVersion: 10};
  assert.deepEqual(offer(listing, '8.30', '  '), {expectedContentVersion: 3, amountCents: 830});
  assert.equal(offer(listing, '8', ' 周四见 ').message, '周四见');
  assert.deepEqual(accept({version: 5, currentRound: 2, listingVersion: 3}, 'WECHAT'), {
    expectedOfferVersion: 5, expectedRound: 2, expectedContentVersion: 3, contactChannels: ['WECHAT']
  });
  assert.deepEqual(reserve({version: 6}, 'EMAIL'), {expectedTradeVersion: 6, contactChannels: ['EMAIL']});
  assert.deepEqual(complete({version: 7}), {expectedTradeVersion: 7});
});

import {draftBody, roundBody, queryFor, marketRoute, tradeState, completionWarning, noticeRoute, retryWrite} from './market.js';

test('incomplete drafts and partial edits do not fabricate absent fields', () => {
  assert.deepEqual(draftBody({title: '桌子', price: ''}, []), {title: '桌子', photoIds: []});
  assert.deepEqual(draftBody({priceMode: 'FREE', price: '2', delivery: ['PUBLIC_MEETUP', 'PICKUP']}, ['a'], 6), {
    priceMode: 'FREE', priceCents: 0, photoIds: ['a'], expectedContentVersion: 6,
    deliveryModes: ['PUBLIC_MEETUP', 'PICKUP']
  });
  assert.throws(() => draftBody({priceMode: 'FIXED', price: '0'}, []));
  assert.equal(draftBody({priceMode: 'FIXED', price: '12.01', originalPrice: '14.95'}, []).originalPriceCents, 1495);
});

test('rounds preserve observed versions, buyer agreement and Unicode boundaries', () => {
  const bid = {version: 4, currentRound: 3, rounds: [{amountCents: 1200}]};
  assert.deepEqual(roundBody(bid, 'AGREE', {message: 'Yes'}), {
    expectedOfferVersion: 4, expectedRound: 3, amountCents: 1200, action: 'AGREE', message: 'Yes'
  });
  assert.equal(roundBody(bid, 'UPDATE', {amount: '12.56', message: '😉'.repeat(200)}).amountCents, 1256);
  assert.throws(() => roundBody(bid, 'COUNTER', {amount: '1', message: '😉'.repeat(201)}));
  assert.throws(() => roundBody(bid, 'UPDATE', {amount: '0', message: ''}));
  assert.deepEqual(accept({...bid, listingVersion: 2}, ['EMAIL', 'PHONE']).contactChannels, ['EMAIL', 'PHONE']);
});

test('search preserves each delivery filter and requires an origin for distances', () => {
  assert.throws(() => queryFor({sort: 'DISTANCE'}));
  assert.throws(() => queryFor({radiusMeters: '2000'}));
  assert.throws(() => queryFor({minPrice: '3', maxPrice: '2.99'}));
  const query = queryFor({q: '  table  ', suburb: 'area', minPrice: '1.02', delivery: ['PICKUP', 'PUBLIC_MEETUP']});
  assert.equal(query.get('minPriceCents'), '102');
  assert.equal(query.get('q'), 'table');
  assert.deepEqual(query.getAll('delivery'), ['PICKUP', 'PUBLIC_MEETUP']);
});

test('pending completion tells the right person to act and distinguishes free from paid', () => {
  const item = {status: 'PENDING_COMPLETION', role: 'BUYER', buyerConfirmedAt: 'time', amountCents: 0};
  assert.match(tradeState(item), /等待卖家/);
  assert.match(tradeState({...item, role: 'SELLER'}), /请你/);
  assert.doesNotMatch(completionWarning(item), /付|款/);
  assert.match(completionWarning({...item, amountCents: 1100}), /付款/);
  assert.match(completionWarning({...item, amountCents: 1100, role: 'SELLER'}), /收到款/);
  assert.match(completionWarning(item), /不可撤销/);
});

test('notification destinations resolve subjects by event type', () => {
  for (const [type, route] of [['N01','offer/x'], ['N22','offer/x'], ['N10','trade/x'],
      ['RESERVATION_LAST_2H','trade/x'], ['LISTING_LAST_3D','listing/x'], ['N25','account']]) {
    assert.equal(noticeRoute({type, subjectId: 'x'}), route);
  }
});

test('an ambiguous write retries the same request, conflicts never replay', async () => {
  let requests = 0;
  const value = await retryWrite(async () => {
    if (++requests === 1) throw new TypeError('connection lost');
    return 'done';
  });
  assert.equal(value, 'done');
  assert.equal(requests, 2);
  await assert.rejects(retryWrite(async () => {
    requests++;
    throw Object.assign(new Error('stale'), {status: 409});
  }));
  assert.equal(requests, 3);
});

test('changing a market filter resets pagination but keeps other filters and the original URL', () => {
  const raw = 'q=desk&delivery=PICKUP&delivery=PUBLIC_MEETUP&source=live&cursor=page2';
  const params = new URLSearchParams(raw);
  assert.equal(marketRoute(params, {q: '', category: 'books'}),
    'market?delivery=PICKUP&delivery=PUBLIC_MEETUP&source=live&category=books');
  assert.equal(params.toString(), raw);
  assert.equal(marketRoute(new URLSearchParams('cursor=page2&source=live'), {source: ''}), 'market');
});
