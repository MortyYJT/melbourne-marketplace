// The HTTP client plus session handling: refresh before expiry, and retry once after a 401.
import {createClient} from './client.js';
import {session, refresh} from './session.js';
import {t} from './i18n/index.js';

const client = createClient({token: session.accessToken, identity: () => session.get()?.id ?? null});

export async function request(path, method = 'GET', body) {
  await session.ensureFresh();
  try {
    return await client.request(path, method, body);
  } catch (error) {
    if (error.status === 401 && session.get() && await refresh()) return client.request(path, method, body);
    throw error;
  }
}

/** Plain-language text for an API error, in the active language. Server wording, codes and references are never shown. */
export function friendly(error) {
  if (['OFFER_ALREADY_OPEN', 'LISTING_LOCKED', 'LISTING_SOLD', 'UNAUTHENTICATED', 'RATE_LIMITED', 'PAYMENT_DEADLINE_PASSED', 'STATE_CONFLICT', 'VERSION_CONFLICT'].includes(error.code)) return t(`err.${error.code}`);
  if (error.status === 401) return t('err.UNAUTHENTICATED');
  if (error.status === 429) return t('err.RATE_LIMITED');
  if (error.status === 404) return t('err.notFound');
  if (error.status === undefined || error.status >= 500) return t('err.server');
  return t('err.generic');
}
