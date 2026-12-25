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

export async function publish(post, fields, photoIds) {
  const {title, description, categoryId, suburbId, price, appearance, functionStatus, delivery} = fields;
  const priceCents = cents(price);
  const draft = await post('/listings', {
    title, description, categoryId, suburbId, priceCents, priceMode: priceCents ? 'NEGOTIABLE' : 'FREE',
    appearance, functionStatus, deliveryModes: [delivery], photoIds
  });
  try {
    return await post('/listings/' + draft.listingId + '/publish', {expectedReadVersion: draft.readVersion});
  } catch (error) {
    // The draft exists. Return to it instead of starting a second listing on retry.
    error.draftId = draft.listingId;
    throw error;
  }
}

export function offer(item, amount, message) {
  const body = {expectedContentVersion: item.contentVersion, amountCents: cents(amount)};
  if (!body.amountCents && item.priceMode === 'NEGOTIABLE') throw new Error('出价需大于零。');
  if (message.trim()) body.message = message.trim();
  return body;
}

export function accept(item, channel) {
  return {expectedOfferVersion: item.version, expectedRound: item.currentRound,
    expectedContentVersion: item.listingVersion, contactChannels: [channel]};
}

export function reserve(trade, channel) {
  return {expectedTradeVersion: trade.version, contactChannels: [channel]};
}

export function complete(trade) {
  return {expectedTradeVersion: trade.version};
}
