// HTTP client: JSON in and out, correlation id on every call, and idempotency keys that survive an uncertain retry.
// `identity` names who is acting (the user id): the key of a retried command must survive a token rotation, so it
// is keyed on the user, not on the access token. Without it the access token is used.
export function createClient({token = () => null, fetcher = fetch, identity = null} = {}) {
  // Preserve the key after an uncertain outcome so a manual retry is the same intent.
  const pending = new Map();
  async function request(path, method = 'GET', body, {signal} = {}) {
    const headers = {Accept: 'application/json, application/problem+json', 'X-Correlation-Id': crypto.randomUUID()};
    const access = token();
    if (access) headers.Authorization = `Bearer ${access}`;
    const fingerprint = JSON.stringify([identity ? identity() : access, method, path, body]);
    if (method !== 'GET') {
      if (!pending.has(fingerprint)) pending.set(fingerprint, crypto.randomUUID());
      headers['Idempotency-Key'] = pending.get(fingerprint);
    }
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const response = await fetcher(path, {method, headers, body: body === undefined ? undefined : JSON.stringify(body), cache: 'no-store', credentials: 'omit', signal});
    const raw = await response.text();
    let data;
    try { data = raw ? JSON.parse(raw) : null; }
    catch { throw new Error(`Server returned an unreadable response (${response.status}). Retry the unchanged action.`); }
    if (!response.ok) {
      if (response.status < 500 && data?.code !== 'REQUEST_IN_PROGRESS') pending.delete(fingerprint);
      const fields = (data?.fieldErrors || []).map(item => `${item.field}: ${item.message}`).join('; ');
      const error = new Error([data?.detail || `Request failed (${response.status})`, fields, data?.code, data?.correlationId && `Reference: ${data.correlationId}`].filter(Boolean).join(' · '));
      error.status = response.status;
      // Structured parts for callers that show their own wording (the message above is for logs).
      Object.assign(error, {code: data?.code, detail: data?.detail, reference: data?.correlationId, fields: data?.fieldErrors || [], retryAfter: response.headers.get('Retry-After')});
      throw error;
    }
    pending.delete(fingerprint);
    return data;
  }
  return {request};
}
