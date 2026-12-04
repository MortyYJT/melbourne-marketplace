// The demo client plus session handling: refresh before expiry, and retry once after a 401.
import {createClient} from '../demo-api.js';
import {session, refresh} from './session.js';

const client = createClient({token: session.accessToken});

export async function request(path, method = 'GET', body) {
  await session.ensureFresh();
  try {
    return await client.request(path, method, body);
  } catch (error) {
    if (error.status === 401 && session.get() && await refresh()) return client.request(path, method, body);
    throw error;
  }
}

/** Plain-language text for an API error. Technical details (codes, references) are never shown. */
export function friendly(error) {
  const known = {
    OFFER_ALREADY_OPEN: 'You already have an open offer on this item.',
    LISTING_LOCKED: 'Someone just reserved this item.',
    LISTING_SOLD: 'This item has been sold.',
    UNAUTHENTICATED: 'Please sign in to continue.',
    RATE_LIMITED: 'That was a bit fast. Please wait a moment and try again.'
  };
  if (known[error.code]) return known[error.code];
  if (error.status === 401) return 'Please sign in to continue.';
  if (error.status === 429) return known.RATE_LIMITED;
  if (error.status === 404) return 'We couldn’t find that. It may have been removed.';
  if (error.fields?.length) return error.fields.map(f => f.message).join(' ');
  if (error.status >= 400 && error.status < 500 && error.detail) return error.detail;
  if (error.status === undefined || error.status >= 500) return 'Something went wrong on our side. Please try again in a moment.';
  return 'That didn’t work. Please check the details and try again.';
}
