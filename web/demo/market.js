// Convert the digits directly. Even the largest supported price must round-trip to the cent.
export function cents(text) {
  const [whole, fraction = ''] = text.trim().split('.');
  const value = Number(whole + fraction.padEnd(2, '0'));
  if (!/^\d+(\.\d{1,2})?$/.test(text.trim()) || !Number.isSafeInteger(value)) {
    throw new Error('请输入有效的澳元金额，最多两位小数。');
  }
  return value;
}

export function dollars(value) {
  const digits = String(value).padStart(3, '0');
  return digits.slice(0, -2) + (digits.endsWith('00') ? '' : '.' + digits.slice(-2));
}

export function draftBody(fields, photoIds, version) {
  const body = {photoIds};
  if (version) body.expectedContentVersion = version;
  for (const name of ['title','description','categoryId','suburbId','appearance','functionStatus',
    'functionNote','brand','model','priceMode']) {
    if (fields[name]?.trim()) body[name] = fields[name].trim();
  }
  if (fields.delivery) body.deliveryModes = [fields.delivery].flat();
  if (fields.originalPrice) body.originalPriceCents = cents(fields.originalPrice);
  if (body.priceMode === 'FREE') body.priceCents = 0;
  else if (fields.price) {
    body.priceCents = cents(fields.price);
    if (body.priceCents === 0) throw new Error('免费赠送请选择“免费”，其他价格须大于零。');
    body.priceMode ||= 'NEGOTIABLE';
  }
  return body;
}

export async function publish(post, fields, photoIds, existing, patch) {
  const body = draftBody(fields, photoIds, existing?.contentVersion);
  const draft = existing ? await patch('/listings/' + existing.listingId, body) : await post('/listings', body);
  try {
    return await post('/listings/' + draft.listingId + '/publish', {expectedReadVersion: draft.readVersion});
  } catch (error) {
    error.draftId = draft.listingId;
    throw error;
  }
}

function proposal(amountCents, message = '') {
  const body = {amountCents};
  if (message.trim()) body.message = message.trim();
  if ([...message.trim()].length > 200) throw new Error('留言最多 200 个字符。');
  return body;
}

export function offer(item, amount, message) {
  const value = cents(amount);
  if (item.priceMode === 'NEGOTIABLE' && !value) throw new Error('出价需大于零。');
  return {expectedContentVersion: item.contentVersion, ...proposal(value, message)};
}

export const offerVersion = item => ({expectedOfferVersion: item.version, expectedRound: item.currentRound});

export function roundBody(item, action, fields) {
  const amount = action === 'AGREE' ? item.rounds.at(-1).amountCents : cents(fields.amount);
  if (!amount) throw new Error('金额需大于零。');
  return {...offerVersion(item), action, ...proposal(amount, fields.message)};
}

export function accept(item, channel) {
  return {...offerVersion(item), expectedContentVersion: item.listingVersion, contactChannels: [channel].flat()};
}

export function reserve(trade, channel) {
  return {expectedTradeVersion: trade.version, contactChannels: [channel].flat()};
}

export function complete(trade) {
  return {expectedTradeVersion: trade.version};
}

export function marketRoute(params, changes) {
  const next = new URLSearchParams(params);
  next.delete('cursor');
  for (const [key, value] of Object.entries(changes)) {
    if (value) next.set(key, value);
    else next.delete(key);
  }
  return next.size ? 'market?' + next : 'market';
}

export function queryFor(fields) {
  if (!fields.suburb && (fields.sort === 'DISTANCE' || fields.radiusMeters)) throw new Error('请先选择出发区域。');
  const query = new URLSearchParams();
  for (const name of ['q', 'category', 'suburb', 'radiusMeters', 'sort']) {
    if (fields[name]?.trim()) query.set(name, fields[name].trim());
  }
  const min = fields.minPrice && cents(fields.minPrice);
  const max = fields.maxPrice && cents(fields.maxPrice);
  if (fields.minPrice && fields.maxPrice && min > max) throw new Error('最低价不能高于最高价。');
  if (fields.minPrice) query.set('minPriceCents', min);
  if (fields.maxPrice) query.set('maxPriceCents', max);
  for (const mode of fields.delivery || []) query.append('delivery', mode);
  return query;
}

export function tradeState(item) {
  const buyer = item.role === 'BUYER';
  switch (item.status) {
    case 'PENDING_CONFIRMATION': return buyer ? '请你确认预订' : '等待买家确认预订';
    case 'RESERVED': return '已预订，请双方安排交接';
    case 'PENDING_COMPLETION':
      if (buyer ? item.buyerConfirmedAt : item.sellerConfirmedAt) return buyer ? '等待卖家确认完成' : '等待买家确认完成';
      return '对方已确认完成，请你核实交接';
    case 'COMPLETED': return '交易已完成';
    case 'EXPIRED': return '买家未在期限内确认，预订已过期';
    case 'CLOSED': return '双方未按时确认完成，交易已关闭';
    case 'CANCELLED': return {BUYER_DECLINED: '买家已拒绝预订', BUYER_CANCELLED: '买家已取消交易',
      SELLER_CANCELLED: '卖家已取消交易'}[item.endReason] || '交易已取消';
  }
}

export function completionWarning(item) {
  const buyer = item.role === 'BUYER';
  const handover = buyer ? '我已收到商品' : '我已交付商品';
  const payment = item.amountCents === 0 ? '' : buyer ? '并已付款' : '并已收到款项';
  return handover + payment + '。此操作不可撤销，首次确认后双方都不能再取消交易。';
}

export function noticeRoute({type, subjectId}) {
  if (['N24','N25'].includes(type)) return 'account';
  if (['LISTING_LAST_3D','N21'].includes(type)) return 'listing/' + subjectId;
  if (/^N0[1-7]$/.test(type) || ['N22','N23'].includes(type)) return 'offer/' + subjectId;
  return 'trade/' + subjectId;
}

// Only call this for a replay-safe operation. The caller keeps the same request and key.
export async function retryWrite(write) {
  try {
    return await write();
  } catch (error) {
    if (error.status && error.status < 500) throw error;
    return write();
  }
}

export function remaining(deadline, now = Date.now()) {
  const seconds = Math.ceil((deadline - now) / 1000);
  if (seconds <= 0) return '已到期，请刷新';
  const days = Math.floor(seconds / 86400);
  const clock = [Math.floor(seconds / 3600) % 24, Math.floor(seconds / 60) % 60, seconds % 60]
    .map(value => String(value).padStart(2, '0')).join(':');
  return '剩余 ' + (days ? days + ' 天 ' : '') + clock;
}

export function purchaseAction(mode) {
  return {FREE: '申请领取', FIXED: '申请购买', NEGOTIABLE: '提交出价'}[mode];
}

export function comparison(asking, proposed) {
  if (asking === 0) return '免费领取';
  if (asking === proposed) return '与标价相同';
  return (asking > proposed ? '低于' : '高于') + '标价 A$' + dollars(Math.abs(asking - proposed));
}
