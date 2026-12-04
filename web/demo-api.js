// Convert decimal AUD text without silently rounding fractional cents.
export function cents(value) {
  if (!/^\d+(\.\d{1,2})?$/.test(value)) throw new Error('Enter an AUD amount with at most two decimal places.');
  const [whole, fraction = ''] = value.split('.');
  const amount = Number(whole) * 100 + Number(fraction.padEnd(2, '0'));
  if (!Number.isSafeInteger(amount)) throw new Error('Amount is too large.');
  return amount;
}

export function createClient({token = () => null, fetcher = fetch} = {}) {
  // Preserve the key after an uncertain outcome so a manual retry is the same intent.
  const pending = new Map();
  async function request(path, method = 'GET', body) {
    const headers = {Accept: 'application/json, application/problem+json', 'X-Correlation-Id': crypto.randomUUID()};
    const access = token();
    if (access) headers.Authorization = `Bearer ${access}`;
    const fingerprint = JSON.stringify([access, method, path, body]);
    if (method !== 'GET') {
      if (!pending.has(fingerprint)) pending.set(fingerprint, crypto.randomUUID());
      headers['Idempotency-Key'] = pending.get(fingerprint);
    }
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const response = await fetcher(path, {method, headers, body: body === undefined ? undefined : JSON.stringify(body), cache: 'no-store', credentials: 'omit'});
    const raw = await response.text();
    let data;
    try { data = raw ? JSON.parse(raw) : null; }
    catch { throw new Error(`Server returned an unreadable response (${response.status}). Retry the unchanged action.`); }
    if (!response.ok) {
      if (response.status < 500 && data?.code !== 'REQUEST_IN_PROGRESS') pending.delete(fingerprint);
      const fields = (data?.fieldErrors || []).map(item => `${item.field}: ${item.message}`).join('; ');
      const error = new Error([data?.detail || `Request failed (${response.status})`, fields, data?.code, data?.correlationId && `Reference: ${data.correlationId}`].filter(Boolean).join(' · '));
      error.status = response.status;
      // Structured parts for callers that show their own wording (the message above stays for demo.js).
      Object.assign(error, {code: data?.code, detail: data?.detail, reference: data?.correlationId, fields: data?.fieldErrors || [], retryAfter: response.headers.get('Retry-After')});
      throw error;
    }
    pending.delete(fingerprint);
    return data;
  }
  return {request};
}
