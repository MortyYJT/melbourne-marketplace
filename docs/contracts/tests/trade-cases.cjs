// Contract/schema checks and a serial race model, not an implementation/concurrency test.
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
const clone = value => structuredClone(value);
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
function amountsMatch(value) {
  return (!value.paymentSimulation || value.paymentSimulation.amountCents===value.amountCents) &&
    (!value.refundSimulation || (value.refundSimulation.amountCents===value.amountCents &&
      value.refundSimulation.paymentId===value.paymentSimulation.id));
}
check('payment/refund use immutable snapshot', amountsMatch(refunded));
check('mismatched refund is invalid business data', !amountsMatch({...refunded,refundSimulation:{...refund,amountCents:999}}));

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

// Enumerate both serial orders at the DB arbitration point; this does not prove real SQL isolation.
function initial() { return {authority:'ELIGIBLE',active:null,trade:null,tradesCreated:[],expiryInbox:new Set(),offers:{a:'OPEN',b:'OPEN'},version:0,
  confirmations:new Set(),payments:0,refunds:0,completedEvents:0,amountCents:1000}; }
function apply(s, action, current=0, signal=expiry) {
  if (action.startsWith('accept')) {
    const key=action.slice(-1);
    if(s.authority!=='ELIGIBLE') return 409;
    if(s.offers[key]!=='OPEN') return 409;
    s.authority='RESERVED';s.active=key;s.trade='RESERVED';s.version=1;s.tradesCreated.push(key);s.offers[key]='ACCEPTED';return 201;
  }
  if(action==='unpublish') {if(s.authority!=='ELIGIBLE')return 409;s.authority='INELIGIBLE';return 200;}
  if(action==='withdrawa') {if(s.offers.a==='WITHDRAWN')return 200;if(s.offers.a!=='OPEN')return 409;s.offers.a='WITHDRAWN';return 200;}
  if(action==='rejecta') {if(s.offers.a==='REJECTED')return 200;if(s.offers.a!=='OPEN')return 409;s.offers.a='REJECTED';return 200;}
  if(action==='pay') {
    if(s.trade==='PAID_SIMULATED')return 200;
    if(s.trade!=='RESERVED'||current>30)return 409;
    s.trade='PAID_SIMULATED';s.version++;s.payments++;return 200;
  }
  if(action==='expire'||action==='scan') {
    if(action==='expire') {
      if(s.expiryInbox.has(signal.eventId))return 200;
      s.expiryInbox.add(signal.eventId);
    } else signal={...expiry,tradeId:s.active==='a'?id(1):id(8),version:s.version};
    if(s.trade!=='RESERVED'||current<=30||signal.version!==s.version||signal.dueAt!==due||
      signal.tradeId!==(s.active==='a'?id(1):id(8)))return 200;
    return apply(s,'cancel');
  }
  if(action==='cancel') {
    if(s.trade==='CANCELLED')return 200;
    if(!['RESERVED','PAID_SIMULATED'].includes(s.trade))return 409;
    if(s.trade==='PAID_SIMULATED')s.refunds++;
    s.trade='CANCELLED';s.version++;s.authority='ELIGIBLE';s.active=null;return 200;
  }
  if(action.startsWith('confirm')) {
    if(s.trade==='COMPLETED')return 200;
    if(s.trade!=='PAID_SIMULATED')return 409;
    const actor=action.slice(7);if(s.confirmations.has(actor))return 200;
    s.confirmations.add(actor);s.version++;
    if(s.confirmations.size===2){s.trade='COMPLETED';s.authority='SOLD';s.active=null;s.completedEvents++;
      for(const key of Object.keys(s.offers))if(s.offers[key]==='OPEN')s.offers[key]='EXPIRED';}
    return 200;
  }
  throw new Error(action);
}
for(const order of [['accepta','acceptb'],['acceptb','accepta'],['accepta','unpublish'],['unpublish','accepta'],
  ['accepta','withdrawa'],['withdrawa','accepta'],['accepta','rejecta'],['rejecta','accepta']]) {
  const s=initial();const result=order.map(op=>apply(s,op));
  check('one winner '+order,result.includes(409));
  check('no second trade created '+order,s.tradesCreated.length<=1);
}
for(const order of [['pay','cancel'],['cancel','pay'],['pay','expire'],['expire','pay']]) {
  const s=initial();apply(s,'accepta');for(const op of order)apply(s,op,31);
  check('timeout/cancel wins after due '+order,s.trade==='CANCELLED'&&s.payments===0&&s.refunds===0);
}
for(const order of [['pay','cancel'],['cancel','pay']]) {
  const s=initial();apply(s,'accepta');for(const op of order)apply(s,op,0);
  check('paid/unpaid cancellation before deadline '+order,s.trade==='CANCELLED'&&s.payments===s.refunds&&s.payments===(order[0]==='pay'?1:0));
}
const boundary=initial();apply(boundary,'accepta');check('payment at exact due is valid',apply(boundary,'pay',30)===200);
for(const order of [['buyer','seller'],['seller','buyer']]) {
  const s=initial();apply(s,'accepta');apply(s,'pay');for(const actor of order)apply(s,'confirm'+actor);
  apply(s,'confirmseller');check('one completion '+order,s.trade==='COMPLETED'&&s.completedEvents===1&&s.authority==='SOLD');
  check('sold cannot reopen '+order,apply(s,'acceptb')===409);
  check('completion expires only unaccepted offers '+order,s.offers.a==='ACCEPTED'&&s.offers.b==='EXPIRED');
}
for(const order of [['confirmseller','cancel'],['cancel','confirmseller']]) {
  const s=initial();apply(s,'accepta');apply(s,'pay');apply(s,'confirmbuyer');for(const op of order)apply(s,op);
  check('last confirm/cancel atomic '+order,(s.trade==='COMPLETED'&&s.refunds===0)||(s.trade==='CANCELLED'&&s.refunds===1));
}
const paidSignal=initial();apply(paidSignal,'accepta');apply(paidSignal,'pay');apply(paidSignal,'expire',31);
check('old timer cannot cancel payment',paidSignal.trade==='PAID_SIMULATED');
const renewed=initial();apply(renewed,'accepta');apply(renewed,'cancel');apply(renewed,'acceptb');apply(renewed,'expire',31);
check('old timer cannot release another trade',renewed.active==='b'&&renewed.trade==='RESERVED');
const early=initial();apply(early,'accepta');apply(early,'expire',0);apply(early,'expire',31);
check('early delivery is a deduplicated no-op',early.trade==='RESERVED');
apply(early,'scan',31);check('DB scan supplies liveness after early ACK',early.trade==='CANCELLED');
const lost=initial();apply(lost,'accepta');apply(lost,'scan',31);
check('DB scan supplies liveness without any MQ delivery',lost.trade==='CANCELLED');
const stale=initial();apply(stale,'accepta');stale.version=2;apply(stale,'expire',31);
check('version mismatch cannot expire',stale.trade==='RESERVED');apply(stale,'scan',31);
check('scan uses the fresh candidate version',stale.trade==='CANCELLED');
const wrongDue=initial();apply(wrongDue,'accepta');apply(wrongDue,'expire',31,{...expiry,dueAt:now});
check('deadline mismatch cannot expire',wrongDue.trade==='RESERVED');
let projectionVersion=0;let updates=0;const inbox=new Set();
for(const value of [{eventId:'new',version:4},{eventId:'new',version:4},{eventId:'old',version:2}]) {
  if(inbox.has(value.eventId))continue;inbox.add(value.eventId);
  if(value.version>projectionVersion){projectionVersion=value.version;updates++;}
}
check('duplicate/older snapshots do not regress projection',projectionVersion===4&&updates===1);
console.log('Trade contract cases: '+cases+' assertions passed (schema/structure + serial race model; no runtime concurrency claim).');
