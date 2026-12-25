import test from 'node:test';
import assert from 'node:assert/strict';
import {areas} from './catalog.js';
import {suburbIndex, matches} from './suburbs.js';

const index = suburbIndex(areas);
const names = query => matches(index, query).map(s => s.name);

test('common suburbs come from the active catalog, and every suburb remains searchable', () => {
  assert.equal(names('').length, 8);
  assert.deepEqual(matches(suburbIndex([]), ''), []);
  for (const area of index) assert.ok(matches(index, area.name).includes(area));
});

test('match postcodes, prefixes, multi-word names and local aliases without guessing a single suburb', () => {
  assert.ok(names('3128').includes('Box Hill South'));
  assert.equal(names(' boxHILL ')[0], 'Box Hill');
  assert.equal(names('博士山')[0], 'Box Hill');
  assert.equal(names('墨大')[0], 'Parkville');
  assert.equal(names('cbd')[0], 'Melbourne');
  assert.equal(names('carlton 3053')[0], 'Carlton');
  assert.deepEqual(names('not-a-suburb'), []);
});
