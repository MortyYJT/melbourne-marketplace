// Hash routes keep this a static site (nginx serves files, no rewrite rules):
//   #/                       home / browse (filters in the query: #/?category=books&suburb=Carlton)
//   #/listing/<id>           listing detail
//   #/sell                   create a listing        #/sell/<id>   edit a listing
//   #/mine                   my listings             #/deals?role=BUYER|SELLER   my offers and trades
const decode = part => { try { return decodeURIComponent(part); } catch { return null; } };

/** Is this hash one of ours? Other hashes (the skip link's #main, in-page anchors) are not routes. */
export const isRoute = (hash = location.hash) => hash === '' || hash === '#' || hash.startsWith('#/');

/** Page numbers from the URL: a whole number, 0 or more. */
export const pageNumber = params => { const n = Number(params.get('page')); return Number.isInteger(n) && n >= 0 && n < 100_000 ? n : 0; };

export function parse(hash = location.hash) {
  const [path, query = ''] = (hash.replace(/^#/, '') || '/').split('?');
  const parts = path.split('/').filter(Boolean);
  const params = new URLSearchParams(query);
  if (parts[0] === 'listing' && parts[1]) { const id = decode(parts[1]); return id ? {name: 'listing', id, params} : {name: 'home', params: new URLSearchParams()}; }
  if (parts[0] === 'sell') { const id = parts[1] ? decode(parts[1]) : null; return {name: 'sell', id, params}; }
  if (parts[0] === 'mine') return {name: 'mine', params};
  if (parts[0] === 'deals') return {name: 'deals', params};
  return {name: 'home', params};
}

export const homeHref = params => `#/${params && [...params].length ? '?' + params : ''}`;
export const listingHref = id => `#/listing/${encodeURIComponent(id)}`;

export function navigate(hash) {
  if (location.hash === hash) dispatchEvent(new HashChangeEvent('hashchange'));
  else location.hash = hash;
}

/** Replace the query without adding history entries or re-rendering (filter changes). */
export function replaceQuery(params) {
  history.replaceState(null, '', `${location.pathname}${location.search}${homeHref(params)}`);
}
