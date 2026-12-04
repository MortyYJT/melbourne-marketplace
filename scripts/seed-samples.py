#!/usr/bin/env python3
"""Create clearly labelled sample listings through the public API (stdlib only).

Usage: SAMPLE_SELLER_PASSWORD=... scripts/seed-samples.py [base-url]   (default http://localhost:8088)
       SAMPLE_SELLER_PASSWORD_FILE=/path/to/file scripts/seed-samples.py [base-url]
The password is read only from the environment or from a file (never from arguments, so it stays out of
process listings and shell history); it must not be committed. Keep it in the server secrets.

Every sample description starts with "[Sample] ", which the web app turns into a "Sample" badge
(web/app/samples.js). The script only creates: it never edits or deletes existing data, and it skips
titles the sample seller already owns, so re-running is safe.
"""
import json
import os
import sys
import urllib.error
import urllib.request
import uuid

BASE = (sys.argv[1] if len(sys.argv) > 1 else 'http://localhost:8088').rstrip('/')
EMAIL = os.environ.get('SAMPLE_SELLER_EMAIL', 'sample-seller@example.test')
PASSWORD = os.environ.get('SAMPLE_SELLER_PASSWORD')
if not PASSWORD and os.environ.get('SAMPLE_SELLER_PASSWORD_FILE'):
    PASSWORD = open(os.environ['SAMPLE_SELLER_PASSWORD_FILE']).read().strip()
if not PASSWORD or not 8 <= len(PASSWORD) <= 72:
    sys.exit('Set SAMPLE_SELLER_PASSWORD or SAMPLE_SELLER_PASSWORD_FILE (8 to 72 characters).')

# (title, category, condition, price in dollars, suburb, description)
SAMPLES = [
    ('Oak dining table, seats six', 'furniture', 'GOOD', 220, 'Fitzroy', 'Solid oak, a few light marks on the top. Easy to take apart for the car.'),
    ('Two-seat linen sofa', 'furniture', 'LIKE_NEW', 340, 'Brunswick', 'Neutral linen cover, removable and washable. From a smoke-free home.'),
    ('27-inch monitor', 'electronics', 'GOOD', 120, 'Docklands', 'Sharp 1440p screen with an adjustable stand. HDMI and DisplayPort cables included.'),
    ('Wireless headphones', 'electronics', 'LIKE_NEW', 85, 'Carlton', 'Noise cancelling, about a year old. Fresh ear pads and the original case.'),
    ('Wool overcoat, size M', 'clothing', 'GOOD', 65, 'Collingwood', 'Charcoal, fully lined. Dry cleaned and ready for winter.'),
    ('Leather ankle boots, size 9', 'clothing', 'FAIR', 40, 'Northcote', 'Well loved and resoled last year. Plenty of wear left.'),
    ('The complete Penguin classics shelf', 'books', 'GOOD', 55, 'Hawthorn', 'Twenty-two paperbacks. Some creased spines, no missing pages.'),
    ('Cookbooks, set of five', 'books', 'LIKE_NEW', 30, 'Prahran', 'Barely cooked from. Great for gifts.'),
    ('Road bike, 54 cm frame', 'sports', 'GOOD', 380, 'Richmond', 'Aluminium frame, recently serviced. New tyres and bar tape.'),
    ('Two-person camping tent', 'sports', 'FAIR', 70, 'St Kilda', 'Three seasons of use, one repaired seam. Pegs and bag included.'),
    ('Terracotta pots, set of eight', 'home', 'GOOD', 25, 'Yarraville', 'Assorted sizes, ready for the balcony garden.'),
    ('Wooden high chair', 'kids', 'GOOD', 45, 'Thornbury', 'Adjustable, with a removable tray. Wipes clean.'),
]


def call(path, method='GET', body=None, token=None):
    headers = {'Accept': 'application/json'}
    if token:
        headers['Authorization'] = f'Bearer {token}'
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        headers['Content-Type'] = 'application/json'
    if method != 'GET':
        headers['Idempotency-Key'] = str(uuid.uuid4())
    request = urllib.request.Request(BASE + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            raw = response.read()
            return response.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as error:
        raw = error.read()
        return error.code, json.loads(raw) if raw else None


status, _ = call('/api/v1/auth/register', 'POST', {'displayName': 'Sample Seller', 'email': EMAIL, 'password': PASSWORD})
if status not in (200, 201, 409):
    sys.exit(f'Registration failed ({status}).')
status, tokens = call('/api/v1/auth/login', 'POST', {'email': EMAIL, 'password': PASSWORD})
if status != 200:
    sys.exit(f'Login failed ({status}). If the account already exists, SAMPLE_SELLER_PASSWORD must be its password.')
token = tokens['accessToken']

status, mine = call('/api/v1/listings/mine?size=100', token=token)
existing = {item['title'] for item in mine['items']} if status == 200 else set()
created = skipped = 0
for title, category, condition, dollars, suburb, text in SAMPLES:
    if title in existing:
        skipped += 1
        continue
    status, item = call('/api/v1/listings', 'POST', {
        'title': title, 'description': '[Sample] ' + text, 'category': category, 'condition': condition,
        'priceCents': dollars * 100, 'suburb': suburb, 'imageRefs': ['samples/placeholder.jpg']}, token)
    if status != 201:
        sys.exit(f'Creating "{title}" failed ({status}): {item}')
    status, _ = call(f"/api/v1/listings/{item['id']}/publish", 'POST', {'expectedContentVersion': item['contentVersion']}, token)
    if status not in (200, 202):
        sys.exit(f'Publishing "{title}" failed ({status}).')
    created += 1
print(f'Sample listings: {created} created, {skipped} already present.')
