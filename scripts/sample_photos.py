"""Shared by scripts/seed-dev-data.py and scripts/m6-04-sample-photos.py: the HTTP calls and the photo steps.

Photos live in scripts/sample-photos/ (already processed to the M6-02 limits: 1600 px / 300 KB and a 400 px /
40 KB `-t.jpg` thumbnail); sources.tsv maps each listing title to its files in display order.
"""
import json
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

PHOTO_DIR = Path(__file__).resolve().parent / 'sample-photos'


def photos_by_title():
    """{title: [file stem, ...]} in the order of sources.tsv (the first one is the cover)."""
    result = {}
    for line in (PHOTO_DIR / 'sources.tsv').read_text(encoding='utf-8').splitlines():
        if line and not line.startswith('#'):
            stem, title = line.split('\t')[:2]
            result.setdefault(title, []).append(stem)
    return result


class Api:
    def __init__(self, base):
        self.base = base.rstrip('/')
        self.token = None

    def call(self, path, method='GET', body=None, data=None, content_type=None):
        """JSON in, JSON out. Every write gets a fresh Idempotency-Key (each call here is one new intent)."""
        headers = {'Accept': 'application/json'}
        if self.token:
            headers['Authorization'] = f'Bearer {self.token}'
        if body is not None:
            data, content_type = json.dumps(body).encode(), 'application/json'
        if content_type:
            headers['Content-Type'] = content_type
        if method != 'GET':
            headers['Idempotency-Key'] = str(uuid.uuid4())
        # A 429 was not processed: wait as told and send the same request again (same key), a few times.
        for _ in range(8):
            request = urllib.request.Request(self.base + path, data=data, method=method, headers=headers)
            try:
                with urllib.request.urlopen(request, timeout=30) as response:
                    raw = response.read()
                    return response.status, json.loads(raw) if raw else None
            except urllib.error.HTTPError as error:
                raw = error.read()
                if error.code == 429:
                    time.sleep(min(int(error.headers.get('Retry-After') or 5), 60))
                    continue
                try:
                    return error.code, json.loads(raw) if raw else None
                except ValueError:
                    return error.code, None
        return 429, None

    def login(self, email, password):
        status, tokens = self.call('/api/v1/auth/login', 'POST', {'email': email, 'password': password})
        if status != 200:
            raise SystemExit(f'Login failed ({status}).')
        self.token = tokens['accessToken']

    def upload(self, stem):
        """POST /api/v1/photos with the parts `image` and `thumb`; returns the new ref (p/<uuid>.jpg)."""
        boundary = uuid.uuid4().hex
        body = b''
        for part, name in (('image', f'{stem}.jpg'), ('thumb', f'{stem}-t.jpg')):
            body += (f'--{boundary}\r\nContent-Disposition: form-data; name="{part}"; filename="{name}"\r\n'
                     f'Content-Type: image/jpeg\r\n\r\n').encode() + (PHOTO_DIR / name).read_bytes() + b'\r\n'
        body += f'--{boundary}--\r\n'.encode()
        status, result = self.call('/api/v1/photos', 'POST', data=body, content_type=f'multipart/form-data; boundary={boundary}')
        if status != 201:
            raise SystemExit(f'Uploading {stem} failed ({status}): {result}')
        return result['ref']

    def listing(self, listing_id):
        status, item = self.call(f'/api/v1/listings/{listing_id}')
        if status != 200:
            raise SystemExit(f'Reading listing {listing_id} failed ({status}).')
        return item

    def replace_photos(self, item, refs):
        """Only drafts and taken-down listings are editable: take an available one down, set imageRefs, publish again.
        Returns the listing as it ends up. A failure stops the run and says which step failed; the listing then stays
        in the state that step left it in (rerunning continues from there)."""
        listing_id = item['id']
        was_available = item['status'] == 'AVAILABLE'
        if was_available:
            status, result = self.call(f'/api/v1/listings/{listing_id}/unpublish', 'POST', {'expectedContentVersion': item['contentVersion']})
            if status != 200:
                raise SystemExit(f'Taking down "{item["title"]}" failed ({status}): {result}')
            item = self.listing(listing_id)
        status, result = self.call(f'/api/v1/listings/{listing_id}', 'PATCH', {'expectedContentVersion': item['contentVersion'], 'imageRefs': refs})
        if status != 200:
            raise SystemExit(f'Setting photos on "{item["title"]}" failed ({status}): {result}')
        item = self.listing(listing_id)
        if was_available:
            status, result = self.call(f'/api/v1/listings/{listing_id}/publish', 'POST', {'expectedContentVersion': item['contentVersion']})
            if status != 200:
                raise SystemExit(f'Publishing "{item["title"]}" again failed ({status}): {result}')
            item = self.listing(listing_id)
        return item


def has_uploaded_photos(item):
    return any(ref.startswith('p/') for ref in item.get('imageRefs') or [])
