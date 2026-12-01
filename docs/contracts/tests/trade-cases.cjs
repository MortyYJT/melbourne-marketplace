// Contract/schema and API structure checks, not an implementation/concurrency test.
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const tools = require('node:module').createRequire(path.resolve('target/contract-tools/package.json'));
const Ajv = tools('ajv/dist/2020');
const addFormats = tools('ajv-formats');
const YAML = tools('yaml');
const directory = path.resolve('docs/contracts');
const api = YAML.parse(fs.readFileSync(path.join(directory, 'trade-api.yaml'), 'utf8'));
const ajv = new Ajv({allErrors: true, strict: false});
addFormats(ajv);
const readSchema = name => JSON.parse(fs.readFileSync(path.join(directory, name), 'utf8'));
const lifecycle = readSchema('trade-lifecycle.schema.json');
const expiration = readSchema('trade-expiration-check-requested.schema.json');
const tradability = readSchema('listing-tradability-changed.schema.json');
for (const schema of [lifecycle, expiration, tradability]) ajv.addSchema(schema);
function schemaRefs(value) {
  if(Array.isArray(value))return value.map(schemaRefs);
  if(value && typeof value==='object')return Object.fromEntries(Object.entries(value).map(([key,child])=>{
    if(key==='$ref' && child.startsWith('#/components/schemas/'))child='urn:trade-contract-cases:api#/$defs/'+child.slice('#/components/schemas/'.length);
    if(key==='$ref' && child.startsWith('trade-lifecycle.schema.json'))child=lifecycle.$id+child.slice('trade-lifecycle.schema.json'.length);
    return [key,schemaRefs(child)];
  }));
  return value;
}
const apiSchema = { $id: 'urn:trade-contract-cases:api', $defs: schemaRefs(api.components.schemas) };
ajv.addSchema(apiSchema);
let cases = 0;
function check(label, condition) { assert.ok(condition, label); cases++; }
function validate(schema, value, expected, label) {
  const valid = schema(value);
  assert.equal(valid, expected, label + ': ' + JSON.stringify(schema.errors)); cases++;
}
const compile = name => ajv.compile({$ref: apiSchema.$id + '#/$defs/' + name});
const id = number => '01950000-0000-7000-8000-' + number.toString(16).padStart(12, '0');
const now = '2026-12-02T10:00:00Z';
const due = '2026-12-02T10:30:00Z';
const payment = {id:id(5), amountCents:1000, currency:'AUD', simulatedAt:now};
const refund = {id:id(6), paymentId:id(5), amountCents:1000, currency:'AUD', simulatedAt:due};
const reserved = {id:id(1), listingId:id(2), offerId:id(3), buyerId:id(4), sellerId:id(7),
  amountCents:1000, currency:'AUD', status:'RESERVED', version:1, paymentDueAt:due,
  buyerConfirmedAt:null, sellerConfirmedAt:null, paymentSimulation:null, refundSimulation:null,
  cancellationReason:null, cancelledAt:null, completedAt:null, createdAt:now, updatedAt:now};
const paid = {...reserved, status:'PAID_SIMULATED', version:2, paymentSimulation:payment};
const confirmed = {...paid, version:3, buyerConfirmedAt:now};
const completed = {...confirmed, status:'COMPLETED', version:4, sellerConfirmedAt:now, completedAt:now};
const cancelled = {...reserved, status:'CANCELLED', version:2, cancellationReason:'PAYMENT_TIMEOUT', cancelledAt:due};
const refunded = {...confirmed, status:'CANCELLED', version:4, cancellationReason:'SELLER_CANCELLED', cancelledAt:due, refundSimulation:refund};
const offer = {id:id(3), listingId:id(2), buyerId:id(4), sellerId:id(7), amountCents:1000, currency:'AUD',
  status:'OPEN', version:1, tradeId:null, createdAt:now, updatedAt:now};

const submit = compile('SubmitOffer');
for (const amountCents of [0,1000,9007199254740991]) validate(submit,{amountCents},true,'valid amount');
for (const value of [{amountCents:-1},{amountCents:0.5},{amountCents:9007199254740992},{amountCents:'1000'},
  {amountCents:null},{},{amountCents:1000,sellerId:id(7)}]) validate(submit,value,false,'invalid submit');
const empty = compile('EmptyCommand');
validate(empty,{},true,'empty command');
validate(empty,null,false,'body required');
validate(empty,[],false,'body must be object');
for (const value of [{amountCents:1},{buyerConfirmedAt:now},{expectedVersion:1},{reason:'anything'}])
  validate(empty,value,false,'server-owned action input');
const offerView = compile('OfferView');
for (const status of ['OPEN','REJECTED','WITHDRAWN','EXPIRED']) validate(offerView,{...offer,status},true,'offer '+status);
validate(offerView,{...offer,status:'ACCEPTED',tradeId:id(1)},true,'accepted offer');
validate(offerView,{...offer,status:'ACCEPTED'},false,'accepted requires trade');
validate(offerView,{...offer,tradeId:id(1)},false,'open has no trade');
validate(offerView,{...offer,status:'ACCEPT_PENDING'},false,'no async pending offer');

const tradeView = compile('TradeView');
for (const value of [reserved,paid,confirmed,{...paid,sellerConfirmedAt:now},completed,cancelled,refunded,
  {...cancelled,cancellationReason:'BUYER_CANCELLED'}]) validate(tradeView,value,true,'valid trade snapshot');
for (const value of [{...reserved,paymentSimulation:payment},{...paid,refundSimulation:refund},
  {...confirmed,sellerConfirmedAt:now},{...completed,sellerConfirmedAt:null},
  {...cancelled,paymentSimulation:payment,refundSimulation:refund},
  {...refunded,refundSimulation:null},{...paid,status:'HANDOVER_PENDING'},
  {...completed,cancelledAt:now},{...reserved,paymentDueAt:'2026-12-02T10:30:00+00:00'}])
  validate(tradeView,value,false,'invalid trade snapshot');
function event(type, trade) {
  const {id:tradeId,...snapshot} = trade;
  return {eventId:id(20),eventType:type,schemaVersion:1,aggregateType:'Trade',tradeId,...snapshot,
    occurredAt:trade.updatedAt,correlationId:'contract-case'};
}
const eventValidator = ajv.getSchema(lifecycle.$id);
const pairs = [['TradeReserved',reserved],['TradePaymentSimulated',paid],['TradeHandoverConfirmed',confirmed],
  ['TradeCompleted',completed],['TradeCancelled',cancelled],['TradeCancelled',refunded]];
for (const [type,value] of pairs) validate(eventValidator,event(type,value),true,type);
for (const value of [event('TradeCompleted',paid),event('TradeHandoverConfirmed',paid),
  {...event('TradeReserved',reserved),version:0},{...event('TradeReserved',reserved),eventId:'01950000-0000-4000-8000-000000000001'},
  {...event('TradeReserved',reserved),schemaVersion:2},{...event('TradeReserved',reserved),secret:'forbidden'}])
  validate(eventValidator,value,false,'invalid lifecycle event');
const expiry = {eventId:id(21),eventType:'TradeExpirationCheckRequested',schemaVersion:1,aggregateType:'Trade',
  tradeId:id(1),version:1,dueAt:due,occurredAt:now,correlationId:'expiry-case'};
const expiryValidator = ajv.getSchema(expiration.$id);
validate(expiryValidator,expiry,true,'expiry trigger');
for (const value of [{...expiry,version:0},{...expiry,dueAt:'not-a-date'},{...expiry,activeTradeId:id(1)}])
  validate(expiryValidator,value,false,'invalid expiry trigger');

const operations = Object.values(api.paths).flatMap(item => Object.entries(item).filter(([method])=>method==='post').map(([,op])=>op));
check('seven mutation routes',operations.length===7);
check('private bearer API',api.security[0].bearerAuth.length===0);
check('idempotency header is mandatory',api.components.parameters.IdempotencyKey.required===true);
const noStore=ajv.compile(api.components.headers.NoStore.schema);
validate(noStore,'no-store',true,'no-store header');
validate(noStore,'no-cache, no-store, max-age=0, must-revalidate',true,'framework no-store directives');
validate(noStore,'private, max-age=60',false,'no-store required');
for (const operation of operations) {
  check(operation.operationId+' requires key',operation.parameters.some(p=>p.$ref==='#/components/parameters/IdempotencyKey'));
  check(operation.operationId+' has key reuse error',Boolean(operation.responses['422']));
  check(operation.operationId+' has no pending success',!operation.responses['202']);
  const success=operation.responses['200']||operation.responses['201'];
  check(operation.operationId+' is no-store',success.headers['Cache-Control'].$ref==='#/components/headers/NoStore');
}

console.log('Trade contract cases: '+cases+' assertions passed (schema/structure only; no runtime concurrency claim).');
