import {retryWrite} from './market.js';
import {createClient} from '../app/client.js';

const csrfKey = 'market-v1-csrf';
const loginKey = 'market-v1-login';
let session;
export let user;

// Tabs share the HttpOnly cookie. Serialize its rotation and only share the CSRF proof,
// never the access token. A different login or logout invalidates this tab's view.
window.addEventListener('storage', event => {
  if (event.key === loginKey) location.reload();
});

async function auth(action, data) {
  const headers = {};
  if (data) headers['Content-Type'] = 'application/json';
  else headers['X-CSRF-Token'] = localStorage.getItem(csrfKey);
  if (action === 'logout') headers.Authorization = 'Bearer ' + session.accessToken;
  const response = await fetch('/api/v1/auth/' + action, {
    method: 'POST', headers, body: JSON.stringify(data), cache: 'no-store'
  });
  if (response.status === 204) return response.text();
  const result = await response.json();
  if (!response.ok) throw Object.assign(new Error(result.message), {status: response.status, code: result.code});
  return result;
}

function remember(value) {
  session = value;
  localStorage.setItem(csrfKey, session.csrfToken);
}

function forget() {
  session = user = null;
  localStorage.removeItem(csrfKey);
  localStorage.removeItem(loginKey);
}

export async function login({displayName, email, password}) {
  await navigator.locks.request(loginKey, async () => {
    if (displayName !== undefined) await auth('register', {displayName, email, password});
    remember(await auth('login', {email, password}));
    localStorage.setItem(loginKey, crypto.randomUUID());
  });
  user = await request('/users/me');
}

async function refresh() {
  await navigator.locks.request(loginKey, async () => {
    if (session && Date.parse(session.expiresAt) > Date.now() + 15000) return;
    try {
      remember(await auth('refresh'));
    } catch (error) {
      if ([401, 403].includes(error.status)) forget();
      throw error;
    }
  });
}

export async function restore() {
  if (localStorage.getItem(csrfKey)) {
    await refresh();
    user = await request('/users/me');
  }
}

export async function logout() {
  await refresh();
  await navigator.locks.request(loginKey, async () => {
    await auth('logout');
    forget();
  });
}

const client = createClient({token: () => session?.accessToken, identity: () => user?.userId});

export async function request(path, method, body) {
  if (session && Date.parse(session.expiresAt) <= Date.now() + 15000) await refresh();
  const send = () => client.request('/api/v1' + path, method, body);
  try {
    return await (method && method !== 'GET' ? retryWrite(send) : send());
  } catch (error) {
    if (error.status === 401) forget();
    throw error;
  }
}

export async function saveProfile(fields) {
  user = await request('/users/me', 'PATCH', fields);
}

export const post = (path, body) => request(path, 'POST', body);

export async function upload({image, thumb}, key) {
  if (Date.parse(session.expiresAt) <= Date.now() + 15000) await refresh();
  const body = new FormData();
  body.append('image', image, 'image.jpg');
  body.append('thumb', thumb, 'thumb.jpg');
  return retryWrite(async () => {
    const response = await fetch('/api/v1/photos', {
      method: 'POST', body, credentials: 'omit',
      headers: {Authorization: 'Bearer ' + session.accessToken, 'Idempotency-Key': key}
    });
    if (!response.ok) throw Object.assign(new Error('照片上传失败，请检查所选照片后重试。'), {status: response.status});
    return (await response.json()).photoId;
  });
}
