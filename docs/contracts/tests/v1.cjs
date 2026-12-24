// Run from the repository root with the dependencies listed in docs/contracts/README.md.
const assert = require('node:assert/strict');
const path = require('node:path');
const tools = require('node:module').createRequire(path.resolve('target/contract-tools/package.json'));
const Ajv = tools('ajv/dist/2020');
const ajv = new Ajv({strict: false, allErrors: true});
tools('ajv-formats')(ajv);

const api = require('../v1/openapi.json');
const operations = Object.values(api.paths).flatMap(methods => Object.values(methods));
const byId = new Map(operations.map(op => [op.operationId, op]));
assert.equal(api.servers[0].url, '/api/v1');
assert.equal(byId.size, operations.length);
assert.equal(operations.length, 44);
assert.deepEqual(api.security, [{Bearer: []}]);
for (const [url, methods] of Object.entries(api.paths)) {
  if (methods.post && !url.startsWith('/auth/')) {
    const key = methods.post.parameters.find(p => p.name === 'Idempotency-Key');
    assert.ok(key?.required && key.in === 'header', url);
  }
}
function checkBody(document, body) {
  const schema = document.content['application/json'].schema;
  const validate = ajv.compile({components: api.components, ...schema});
  assert.ok(validate(body), ajv.errorsText(validate.errors));
}
const examples = require('../v1/http.examples.json');
for (const example of examples) {
  const op = byId.get(example.operationId);
  checkBody(op.requestBody, example.request);
  checkBody(op.responses[201] ?? op.responses[200], example.response);
}

const schema = require('../v1/events.schema.json');
const events = require('../v1/events.examples.json');
const validateEvent = ajv.compile(schema);
const names = schema.oneOf.map(variant => variant.properties.eventType.const);
assert.equal(new Set(names).size, 16);
assert.deepEqual(events.map(e => e.eventType).sort(), names.sort());
const ids = {TRADE: 'tradeId', LISTING: 'listingId', OFFER: 'offerId', RISK: 'userId'};
for (const event of events) {
  assert.ok(validateEvent(event), ajv.errorsText(validateEvent.errors));
  assert.equal(validateEvent({...event, schemaVersion: 2}), false);
  const {eventType, payload} = event;
  const reminder = eventType === 'ReminderDue';
  const id = reminder ? 'subjectId' : ids[event.aggregateType];
  assert.equal(event.aggregateId, payload[id]);
  if (reminder || eventType === 'ReservationExpiryCheck') {
    assert.equal(event.dueAt, payload.dueAt);
    assert.equal(event.generation, reminder ? payload.generation : payload.expectedVersion);
  }
  if (reminder) {
    assert.equal(event.node, payload.node);
    assert.equal(event.aggregateType, payload.subjectType);
  }
}
console.log('Checked %d operations, %d HTTP examples and %d event examples.',
  byId.size, examples.length, events.length);
