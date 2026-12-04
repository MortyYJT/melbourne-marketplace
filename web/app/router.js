// Hash routes keep this a static site (nginx serves files, no rewrite rules):
//   #/                       home / browse (filters in the query: #/?category=books&suburb=Carlton)
//   #/listing/<id>           listing detail
//   #/sell                   create a listing        #/sell/<id>   edit a listing
//   #/mine                   my listings             #/deals?role=BUYER|SELLER   my offers and trades
export function parse(hash = location.hash) {
  const [path, query = ''] = (hash.replace(/^#/, '') || '/').split('?');
  const parts = path.split('/').filter(Boolean);
  const params = new URLSearchParams(query);
  if (parts[0] === 'listing' && parts[1]) return {name: 'listing', id: decodeURIComponent(parts[1]), params};
  if (parts[0] === 'sell') return {name: 'sell', id: parts[1] ? decodeURIComponent(parts[1]) : null, params};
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
