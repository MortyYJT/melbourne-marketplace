#!/usr/bin/env python3
"""One-off for M6-04: give the sample seller's twelve listings their photos on a running site.

Usage: scripts/m6-04-sample-photos.py BASE_URL --backup FILE [--apply]
Env:   SAMPLE_SELLER_EMAIL (default sample-seller@example.test)
       SAMPLE_SELLER_PASSWORD, or SAMPLE_SELLER_PASSWORD_FILE (a file holding only the password)

It signs in as that seller and only looks at the seller's own listings (GET /api/v1/listings/mine), so no other
user's listing can be touched. Of those, only titles listed in scripts/sample-photos/sources.tsv that have no
uploaded photo yet are changed. Before any change it writes those listings, as the API returns them, to the
--backup file (JSON). Without --apply it only prints the plan.

Per listing, the normal seller steps (M6-02): upload each photo (POST /api/v1/photos), take the listing down,
set imageRefs, publish it again. Re-running skips listings that already have uploaded photos.
"""
import argparse
import json
import os
import sys
from pathlib import Path

from sample_photos import Api, has_uploaded_photos, photos_by_title

parser = argparse.ArgumentParser()
parser.add_argument('base')
parser.add_argument('--backup', required=True, type=Path)
parser.add_argument('--apply', action='store_true')
args = parser.parse_args()

email = os.environ.get('SAMPLE_SELLER_EMAIL', 'sample-seller@example.test')
password = os.environ.get('SAMPLE_SELLER_PASSWORD')
if not password and os.environ.get('SAMPLE_SELLER_PASSWORD_FILE'):
    password = Path(os.environ['SAMPLE_SELLER_PASSWORD_FILE']).read_text().strip()
if not password:
    sys.exit('Set SAMPLE_SELLER_PASSWORD or SAMPLE_SELLER_PASSWORD_FILE.')

api = Api(args.base)
api.login(email, password)
status, mine = api.call('/api/v1/listings/mine?size=100')
if status != 200:
    sys.exit(f'Could not list the seller\'s listings ({status}).')
photos = photos_by_title()
targets = [item for item in mine['items'] if item['title'] in photos]
missing = sorted(set(photos) - {item['title'] for item in targets})
todo = [item for item in targets if not has_uploaded_photos(item)]
print(f'{len(mine["items"])} listings of {email}; {len(targets)} match the photo list, {len(todo)} still need photos.')
if missing:
    print('No listing for: ' + ', '.join(missing))
for item in todo:
    print(f'  {item["status"]:<9} {item["title"]}  {item["imageRefs"]} -> {len(photos[item["title"]])} photo(s)')
if any(item['status'] not in ('AVAILABLE', 'OFFLINE', 'DRAFT') for item in todo):
    sys.exit('A listing is reserved or sold; stopping without changes (it cannot be edited).')
if not args.apply:
    sys.exit('Dry run: nothing changed. Add --apply to make the changes.')

args.backup.write_text(json.dumps(targets, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
print(f'Backup of {len(targets)} listings written to {args.backup}.')
for item in todo:
    refs = [api.upload(stem) for stem in photos[item['title']]]
    done = api.replace_photos(item, refs)
    print(f'  {done["status"]:<9} {done["title"]}  {done["imageRefs"]}')
print('Done.')
