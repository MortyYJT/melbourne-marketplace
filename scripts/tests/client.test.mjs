import test from 'node:test';
import assert from 'node:assert/strict';
import { createClient, cents } from '../../web/demo-api.js';

test('money uses decimal input and rejects fractional cents / unsafe integers', () => {
  assert.equal(cents('12.05'), 1205);
  assert.equal(cents('0'), 0);
  for (const value of ['1.001', '-1', '1e2', '90071992547410.00']) assert.throws(() => cents(value));
});
test('uncertain command retry retains its key; successful next intent gets a new key', async () => {
  const requests = [];
  const client = createClient({token: () => 'test-token', fetcher: async (url, options) => {
    requests.push(options);
    return requests.length === 1
      ? new Response(JSON.stringify({code:'UPSTREAM_UNAVAILABLE', detail:'Try again', correlationId:'test-42'}), {status:503})
      : new Response('{}');
  }});
  await assert.rejects(client.request('/api/test', 'POST', {value:1}), /Try again/);
  await client.request('/api/test', 'POST', {value:1});
  await client.request('/api/test', 'POST', {value:1});
  assert.equal(requests[0].headers['Idempotency-Key'], requests[1].headers['Idempotency-Key']);
  assert.notEqual(requests[1].headers['Idempotency-Key'], requests[2].headers['Idempotency-Key']);
  assert.equal(requests[0].headers.Authorization, 'Bearer test-token');
  assert.equal(requests[0].cache, 'no-store');
});
test('problem errors retain code, correlation and field messages', async () => {
  const client = createClient({fetcher: async () => new Response(JSON.stringify({code:'VALIDATION_FAILED',detail:'Invalid',correlationId:'c-42',fieldErrors:[{field:'title',message:'required'}]}),{status:400})});
  await assert.rejects(client.request('/api/test','POST',{}), error => error.message.includes('title: required') && error.message.includes('c-42'));
});
