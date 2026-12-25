import {areas, groups} from './catalog.js';
import {examples} from './examples.js';

export {areas, groups};

export const samples = examples.map(entry => {
  const group = groups.find(g => g.code === entry.category);
  const parent = groups.find(g => g.id === group.parentId);
  const area = areas.find(a => a.name === entry.area);
  const cover = {url: 'demo/photos/' + entry.id + '.jpg'};
  const images = [cover];
  if (entry.secondPhoto) images.push({url: 'demo/photos/' + entry.id + '-2.jpg'});
  const terms = [entry.title, entry.tags, entry.description, area.name, area.postcode,
    group.nameZh, group.nameEn, parent.nameZh, parent.nameEn];
  return {...entry, sample: true, listingId: 'sample-' + entry.id, status: 'AVAILABLE',
    categoryId: group.id, parentId: parent.id, suburbId: area.id, cover, images,
    terms: terms.join(' ').toLowerCase()};
});

// Use the same rounded distance between suburb centres as the V6 migration.
function distance(a, b) {
  const rad = Math.PI / 180;
  const lat = Math.sin((b.lat - a.lat) * rad / 2);
  const lng = Math.sin((b.lng - a.lng) * rad / 2);
  const h = lat * lat + Math.cos(a.lat * rad) * Math.cos(b.lat * rad) * lng * lng;
  return Math.round(2 * 6371008.8 * Math.asin(Math.sqrt(h)));
}

export function findSamples(params) {
  if (params.has('cursor') || params.get('source') === 'live') return [];
  const terms = (params.get('q') || '').toLowerCase().trim().split(/\s+/);
  const category = params.get('category');
  const modes = params.getAll('delivery');
  const origin = areas.find(a => a.id === params.get('suburb'));
  const matches = [];
  for (const entry of samples) {
    if (!terms.every(term => entry.terms.includes(term))) continue;
    if (category && category !== entry.parentId && category !== entry.categoryId) continue;
    if (modes.length && !modes.some(m => entry.deliveryModes.includes(m))) continue;
    if (params.has('minPriceCents') && entry.priceCents < Number(params.get('minPriceCents'))) continue;
    if (params.has('maxPriceCents') && entry.priceCents > Number(params.get('maxPriceCents'))) continue;
    const distanceMeters = origin && distance(origin, areas.find(a => a.id === entry.suburbId));
    if (params.has('radiusMeters') && distanceMeters > Number(params.get('radiusMeters'))) continue;
    matches.push({...entry, distanceMeters});
  }
  switch (params.get('sort')) {
    case 'PRICE_ASC': return matches.sort((a, b) => a.priceCents - b.priceCents);
    case 'PRICE_DESC': return matches.sort((a, b) => b.priceCents - a.priceCents);
    case 'DISTANCE': return matches.sort((a, b) => a.distanceMeters - b.distanceMeters);
    default: return matches;
  }
}
