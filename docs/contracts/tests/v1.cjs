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
assert.deepEqual(api.components.securitySchemes, {
  Bearer: {type: 'http', scheme: 'bearer', bearerFormat: 'JWT'},
  Refresh: {type: 'apiKey', in: 'cookie', name: 'refresh_token'},
  CSRF: {type: 'apiKey', in: 'header', name: 'X-CSRF-Token'},
});

// Pin the client-facing identity independently of the OpenAPI operation count.
const routes = {
  register: 'POST /auth/register',
  login: 'POST /auth/login',
  refresh: 'POST /auth/refresh',
  logout: 'POST /auth/logout',
  me: 'GET /users/me',
  updateMe: 'PATCH /users/me',
  myRisk: 'GET /users/me/risk',
  myContacts: 'GET /users/me/contacts',
  setContact: 'PUT /users/me/contacts/{channel}',
  deleteContact: 'DELETE /users/me/contacts/{channel}',
  categories: 'GET /categories',
  suburbs: 'GET /suburbs',
  uploadPhoto: 'POST /photos',
  listListings: 'GET /listings',
  createListing: 'POST /listings',
  searchListings: 'GET /search/listings',
  myListings: 'GET /listings/mine',
  listing: 'GET /listings/{id}',
  editListing: 'PATCH /listings/{id}',
  publish: 'POST /listings/{id}/publish',
  unpublish: 'POST /listings/{id}/unpublish',
  renew: 'POST /listings/{id}/renew',
  markSold: 'POST /listings/{id}/mark-sold',
  favorites: 'GET /favorites',
  favorite: 'PUT /favorites/{listingId}',
  unfavorite: 'DELETE /favorites/{listingId}',
  submitOffer: 'POST /listings/{id}/offers',
  listingOffers: 'GET /listings/{id}/offers',
  myOffers: 'GET /offers/mine',
  offer: 'GET /offers/{id}',
  addRound: 'POST /offers/{id}/rounds',
  withdraw: 'POST /offers/{id}/withdraw',
  reject: 'POST /offers/{id}/reject',
  accept: 'POST /offers/{id}/accept',
  myTrades: 'GET /trades/mine',
  trade: 'GET /trades/{id}',
  confirmReservation: 'POST /trades/{id}/confirm-reservation',
  decline: 'POST /trades/{id}/decline',
  cancel: 'POST /trades/{id}/cancel',
  complete: 'POST /trades/{id}/confirm-completion',
  tradeContacts: 'GET /trades/{id}/contacts',
  replaceGrants: 'PUT /trades/{id}/contacts',
  notifications: 'GET /notifications',
  readNotification: 'PUT /notifications/{id}/read',
};
const guestReads = new Set(['categories', 'suburbs', 'listListings', 'searchListings', 'listing']);
function securityFor(id) {
  if (guestReads.has(id)) return [{}, {Bearer: []}];
  if (id === 'register' || id === 'login') return [];
  if (id === 'refresh') return [{Refresh: [], CSRF: []}];
  if (id === 'logout') return [{Bearer: [], Refresh: [], CSRF: []}];
  return [{Bearer: []}];
}

assert.equal(Object.keys(routes).length, operations.length);
for (const [url, methods] of Object.entries(api.paths)) {
  for (const [verb, op] of Object.entries(methods)) {
    const id = op.operationId;
    assert.equal(routes[id], verb.toUpperCase() + ' ' + url);
    assert.deepEqual(op.security === undefined ? api.security : op.security, securityFor(id), id);
    const needsBody = (verb === 'post' && id !== 'refresh' && id !== 'logout')
      || verb === 'patch' || id === 'replaceGrants' || id === 'setContact';
    if (needsBody) assert.equal(op.requestBody?.required, true, id);
    if ((verb === 'post' && !url.startsWith('/auth/')) || id === 'editListing') {
      const key = op.parameters?.find(p => p.name === 'Idempotency-Key');
      assert.ok(key?.required === true && key.in === 'header', id);
      assert.deepEqual(key.schema, {type: 'string', minLength: 1, maxLength: 128}, id);
    }
  }
}

function checkBody(document, body) {
  const schema = document.content['application/json'].schema;
  const validate = ajv.compile({components: api.components, ...schema});
  assert.ok(validate(body), ajv.errorsText(validate.errors));
}
const examples = require('../v1/http.examples.json');
assert.deepEqual(examples.map(e => e.operationId).sort(), ['accept', 'confirmReservation', 'submitOffer']);
for (const example of examples) {
  const op = byId.get(example.operationId);
  checkBody(op.requestBody, example.request);
  checkBody(op.responses[201] ?? op.responses[200], example.response);
}

// A stale screen must identify the round it displayed, even if its amount still matches.
const accept = examples.find(e => e.operationId === 'accept');
const withoutRound = {...accept.request};
delete withoutRound.expectedRound;
assert.throws(() => checkBody(byId.get('accept').requestBody, withoutRound), /expectedRound/);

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
