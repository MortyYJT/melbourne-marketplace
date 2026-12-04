// One session shared with the demo pages (same sessionStorage key), with automatic refresh.
// Contract (docs/contracts/user-api.yaml): a refresh token is single use and rotates; attempts must be
// serialized, and a refresh whose response may have been lost must not be retried automatically.
import {createClient} from '../demo-api.js';

const KEY = 'marketplace-session';
const LEAD_MS = 60_000;          // refresh this long before the access token expires
const listeners = new Set();
const bare = createClient();     // unauthenticated calls: login, register, refresh
let state = read();
let inflight = null;
let timer = null;

function read() {
  try { return JSON.parse(sessionStorage.getItem(KEY) || 'null'); } catch { return null; }
}

function expiryOf(tokens) {
  if (tokens.accessTokenExpiresIn) return Date.now() + tokens.accessTokenExpiresIn * 1000;
  try { return JSON.parse(atob(tokens.accessToken.split('.')[1].replace(/-/g, '+').replace(/_/g, '/'))).exp * 1000; }
  catch { return Date.now() + 14 * 60_000; }
}

function publish(next, reason) {
  state = next;
  if (next) sessionStorage.setItem(KEY, JSON.stringify(next)); else sessionStorage.removeItem(KEY);
  schedule();
  for (const listener of listeners) listener(state, reason);
}

function schedule() {
  clearTimeout(timer);
  if (!state?.expiresAt) return;
  timer = setTimeout(() => { refresh(); }, Math.max(1_000, state.expiresAt - Date.now() - LEAD_MS));
}

/** Rotate the token pair. Resolves true on success; false (and signs out) when the session cannot continue. */
export function refresh() {
  if (!state?.refreshToken) return Promise.resolve(false);
  if (inflight) return inflight;
  const used = state.refreshToken;
  inflight = bare.request('/api/v1/auth/refresh', 'POST', {refreshToken: used})
    .then(tokens => {
      publish({...state, accessToken: tokens.accessToken, refreshToken: tokens.refreshToken, expiresAt: expiryOf(tokens)}, 'refreshed');
      return true;
    })
    .catch(() => {
      // Rejected, reused or outcome unknown: never retry the same token, so ask for a new sign-in.
      publish(null, 'expired');
      return false;
    })
    .finally(() => { inflight = null; });
  return inflight;
}

export const session = {
  get: () => state,
  accessToken: () => state?.accessToken ?? null,
  subscribe(listener) { listeners.add(listener); return () => listeners.delete(listener); },

  /** Await a refresh first if the access token is about to expire. */
  async ensureFresh() {
    if (state && state.expiresAt - Date.now() < LEAD_MS / 2) await refresh();
  },

  async signIn(email, password) {
    const tokens = await bare.request('/api/v1/auth/login', 'POST', {email, password});
    const profile = await createClient({token: () => tokens.accessToken}).request('/api/v1/users/me');
    publish({accessToken: tokens.accessToken, refreshToken: tokens.refreshToken, expiresAt: expiryOf(tokens),
      id: profile.id, name: profile.displayName, email: profile.email}, 'signed-in');
  },

  async register(displayName, email, password) {
    await bare.request('/api/v1/auth/register', 'POST', {displayName, email, password});
    await this.signIn(email, password);
  },

  async signOut() {
    const current = state;
    publish(null, 'signed-out');
    if (current) { try { await createClient({token: () => current.accessToken}).request('/api/v1/auth/logout', 'POST', {refreshToken: current.refreshToken}); } catch { /* already signed out locally */ } }
  }
};

// Sessions created by demo.js have no expiry: assume the remaining life is short and refresh soon.
if (state && !state.expiresAt) state = {...state, expiresAt: Date.now() + LEAD_MS};
schedule();
document.addEventListener('visibilitychange', () => { if (!document.hidden) session.ensureFresh(); });
