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
