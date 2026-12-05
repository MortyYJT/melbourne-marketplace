// One session shared by every tab of the site (localStorage).
// Contract (docs/contracts/user-api.yaml): a refresh token is single use and rotates, so
//  - refreshes are serialized across tabs with navigator.locks, and the stored session is re-read inside the lock:
//    if another tab already rotated the token, this tab adopts the result and makes no network call;
//  - a refresh whose outcome is unknown (network error, timeout, 5xx) or that the server rejects ends the session; the
//    same token is never retried. A 429 was not processed: the lock is released at once, the session is kept and the
//    refresh is rescheduled after Retry-After (nothing ever sleeps inside the lock);
//  - sign-out waits for any refresh in flight, then runs under the same lock and revokes with the newest stored tokens;
//  - a generation counter (epoch) drops late results after a sign-in or sign-out.
// The `storage` event carries sign-in, sign-out and rotation to the other tabs.
import {createClient} from './client.js';

const KEY = 'marketplace-session';
const LEAD_MS = 60_000;          // refresh this long before the access token expires
const storageOk = (() => { try { localStorage.setItem(KEY + '-probe', '1'); localStorage.removeItem(KEY + '-probe'); return true; } catch { return false; } })();
const listeners = new Set();
const bare = createClient();     // unauthenticated calls: login, register, refresh
let state = read();
let inflight = null, timer = null, epoch = 0;
let retryAt = 0;   // after a 429 on refresh: no refresh call before this time (the endpoint is rate limited)

function read() {
  try { return JSON.parse(localStorage.getItem(KEY) || 'null'); } catch { return null; }
}
function write(value) {
  try { value ? localStorage.setItem(KEY, JSON.stringify(value)) : localStorage.removeItem(KEY); } catch { /* storage blocked: this tab keeps its own copy */ }
}

function expiryOf(tokens) {
  if (tokens.accessTokenExpiresIn) return Date.now() + tokens.accessTokenExpiresIn * 1000;
  try { return JSON.parse(atob(tokens.accessToken.split('.')[1].replace(/-/g, '+').replace(/_/g, '/'))).exp * 1000; }
  catch { return Date.now() + 14 * 60_000; }
}

const notify = reason => { for (const listener of listeners) listener(state, reason); };

function publish(next, reason) {
  state = next;
  retryAt = 0;
  write(next);
  schedule();
  notify(reason);
}

/** Take over whatever another tab (or an earlier page load) stored. */
function adopt() {
  if (!storageOk) return;   // nothing is shared when storage is blocked
  const was = state;
  const next = read();
  if (JSON.stringify(was) === JSON.stringify(next)) return;
  if (was?.id !== next?.id) epoch++;
  state = next;
  schedule();
  // Whenever the user changes (including sign-out then sign-in as someone else) views must start over.
  notify(was?.id !== next?.id ? (next ? 'signed-in' : 'signed-out') : 'refreshed');
}

function schedule() {
  clearTimeout(timer);
  if (!state?.expiresAt) return;
  timer = setTimeout(() => { refresh(); }, Math.max(1_000, state.expiresAt - Date.now() - LEAD_MS));
}

const withLock = work => (navigator.locks ? navigator.locks.request('marketplace-refresh', work) : work());

/** Rotate the token pair. Resolves true when new tokens are in place or another tab rotated them; false otherwise
 *  (the session ended, or the server asked us to wait and the refresh was rescheduled). */
export function refresh() {
  if (!state?.refreshToken || Date.now() < retryAt) return Promise.resolve(false);   // nothing to rotate, or told to wait
  if (inflight) return inflight;
  const used = state.refreshToken, started = epoch;
  const current = () => epoch === started && state?.refreshToken === used;
  inflight = withLock(async () => {
    const stored = read();
    if (storageOk && stored?.refreshToken !== used) { adopt(); return Boolean(state); }   // another tab rotated (or signed out) first
    try {
      const tokens = await bare.request('/api/v1/auth/refresh', 'POST', {refreshToken: used}, {signal: AbortSignal.timeout(15_000)});
      if (!current()) return Boolean(state);
      publish({...state, accessToken: tokens.accessToken, refreshToken: tokens.refreshToken, expiresAt: expiryOf(tokens)}, 'refreshed');
      return true;
    } catch (error) {
      if (error.status === 429) {                    // not processed: the same token is still good, try again later
        if (current()) {
          const wait = Math.min(60, Number(error.retryAfter) || 5) * 1000;
          retryAt = Date.now() + wait;               // the 6 s pollers' 401s must not hit the limited endpoint meanwhile
          clearTimeout(timer);
          timer = setTimeout(() => { refresh(); }, wait);
        }
        return false;
      }
      if (current()) publish(null, 'expired');       // rejected, reused, timed out or outcome unknown: ask for a new sign-in
      return false;
    }
  }).finally(() => { inflight = null; });
  return inflight;
}

export const session = {
  get: () => state,
  accessToken: () => state?.accessToken ?? null,
  subscribe(listener) { listeners.add(listener); return () => listeners.delete(listener); },

  /** Await a refresh first if the access token is about to expire. */
  async ensureFresh() {
    if (inflight) await inflight;
    if (state && state.expiresAt - Date.now() < LEAD_MS / 2) await refresh();
  },

  async signIn(email, password) {
    const tokens = await bare.request('/api/v1/auth/login', 'POST', {email, password});
    const profile = await createClient({token: () => tokens.accessToken}).request('/api/v1/users/me');
    epoch++;
    publish({accessToken: tokens.accessToken, refreshToken: tokens.refreshToken, expiresAt: expiryOf(tokens),
      id: profile.id, name: profile.displayName, email: profile.email}, 'signed-in');
  },

  async register(displayName, email, password) {
    await bare.request('/api/v1/auth/register', 'POST', {displayName, email, password});
    await this.signIn(email, password);
  },

  async signOut() {
    await this.ensureFresh();            // a live access token for the revoke call
    // Under the refresh lock, with whatever is stored now: another tab may have rotated the tokens meanwhile.
    const current = await withLock(async () => {
      const latest = storageOk ? read() : state;
      if (!latest) { adopt(); return null; }
      epoch++;
      publish(null, 'signed-out');
      return latest;
    });
    if (!current) return;
    try { await createClient({token: () => current.accessToken}).request('/api/v1/auth/logout', 'POST', {refreshToken: current.refreshToken}); }
    catch { /* already signed out locally */ }
  }
};

// A session written without an expiry: assume the remaining life is short and refresh soon.
if (state && !state.expiresAt) state = {...state, expiresAt: Date.now() + LEAD_MS};
schedule();
addEventListener('storage', event => { if (event.key === KEY || event.key === null) adopt(); });
addEventListener('pageshow', event => { if (event.persisted) adopt(); });
document.addEventListener('visibilitychange', () => { if (!document.hidden) { adopt(); session.ensureFresh(); } });
