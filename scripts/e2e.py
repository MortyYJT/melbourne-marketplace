"""Public-API end-to-end flow. Requires only curl + Python; does not access service databases."""
import json
from pathlib import Path
import subprocess
import sys
import time
import uuid

base = sys.argv[1].rstrip('/')
SAMPLE = Path(__file__).resolve().parents[1] / 'web/img/static/no-photo-t.jpg'   # a real 400x300 JPEG that ships with the site


def call(method, path, body=None, token=None, expected=200):
    args = ['curl', '--silent', '--show-error', '--connect-timeout', '5', '--max-time', '20',
            '--write-out', '\n%{http_code}', '-X', method, base + path,
            '-H', 'Accept: application/json, application/problem+json']
    if token:
        args += ['-H', 'Authorization: Bearer ' + token]
    if method != 'GET':
        args += ['-H', 'Idempotency-Key: ' + str(uuid.uuid4())]
    if body is not None:
        args += ['-H', 'Content-Type: application/json', '--data-binary', json.dumps(body)]
    result = subprocess.run(args, capture_output=True, text=True)
    if result.returncode:
        # CalledProcessError would print curl arguments, including bearer/password data.
        raise RuntimeError(f'{method} {path}: transport failed: {result.stderr.strip()}')
    raw, status = result.stdout.rsplit('\n', 1)
    data = json.loads(raw) if raw else None
    if int(status) != expected:
        raise AssertionError(f'{method} {path}: expected {expected}, got {status}: {data}')
    return data


def upload_photo(token, key):
    """POST /api/v1/photos with the sample JPEG as both parts; returns the response body."""
    result = subprocess.run(['curl', '--silent', '--show-error', '--max-time', '20', '--write-out', '\n%{http_code}', '-X', 'POST', base + '/api/v1/photos',
        '-H', 'Authorization: Bearer ' + token, '-H', 'Idempotency-Key: ' + key,
        '-F', f'image=@{SAMPLE};type=image/jpeg', '-F', f'thumb=@{SAMPLE};type=image/jpeg'], capture_output=True, text=True)
    raw, status = result.stdout.rsplit('\n', 1)
    if int(status) != 201:
        raise AssertionError(f'POST /api/v1/photos: expected 201, got {status}: {raw}')
    return json.loads(raw)


def served(ref):
    """Fetch /photos/<ref> through the web server; returns (status, lower-cased headers)."""
    result = subprocess.run(['curl', '--silent', '--max-time', '20', '-D', '-', '-o', '/dev/null', base + '/photos/' + ref], capture_output=True, text=True)
    lines = result.stdout.lower().splitlines()
    return int(lines[0].split()[1]), dict(line.split(': ', 1) for line in lines[1:] if ': ' in line)


def account(role):
    email = f'e2e-{role}-{uuid.uuid4().hex}@example.test'
    password = uuid.uuid4().hex
    call('POST', '/api/v1/auth/register', {'email': email, 'password': password, 'displayName': 'E2E ' + role}, expected=201)
    return call('POST', '/api/v1/auth/login', {'email': email, 'password': password})['accessToken']


def wait_listing(id, status, token):
    for attempt in range(60):
        view = call('GET', '/api/v1/listings/' + id, token=token)
        if view['status'] == status:
            return view
        time.sleep(1)
    raise AssertionError(f'Listing {id}: wanted {status}, last status {view["status"]}')


def reserve(seller, buyer, suffix, created, refs=('static/no-photo.jpg',)):
    listing = call('POST', '/api/v1/listings', {'title': 'E2E desk ' + suffix, 'description': 'End-to-end test listing.',
        'category': 'furniture', 'condition': 'GOOD', 'priceCents': 12500, 'imageRefs': list(refs), 'suburb': 'Carlton'}, seller, 201)
    id = listing['id']
    created.append((id, seller))
    call('POST', f'/api/v1/listings/{id}/publish', {'expectedContentVersion': listing['contentVersion']}, seller)
    wait_listing(id, 'AVAILABLE', buyer)
    offer = call('POST', f'/api/v1/listings/{id}/offers', {'amountCents': 12000}, buyer, 201)
    trade = call('POST', f'/api/v1/offers/{offer["id"]}/accept', {}, seller, 201)
    wait_listing(id, 'RESERVED', buyer)
    return id, trade['id']


def cleanup_listing(id, seller):
    path = '/api/v1/listings/' + id
    listing = call('GET', path, token=seller)
    if listing['status'] == 'RESERVED':
        print(f'SKIP cleanup {id}: still RESERVED; leave the active trade intact.', flush=True)
        return
    if listing['status'] == 'AVAILABLE':
        call('POST', path + '/unpublish', {'expectedContentVersion': listing['contentVersion']}, seller)
        listing = call('GET', path, token=seller)
    # Archive hides SOLD without reopening it, and also hides drafts/offline listings.
    call('DELETE', path + '?expectedContentVersion=' + str(listing['contentVersion']), token=seller, expected=204)
    print(f'PASS cleanup archived {id} ({listing["status"]})', flush=True)


def main():
    seller, buyer = account('seller'), account('buyer')
    created = []
    try:
        key = str(uuid.uuid4())
        photo = upload_photo(seller, key)
        assert photo['ref'].startswith('p/') and photo['ref'].endswith('.jpg') and photo['width'] == 400 and photo['height'] == 300, photo
        assert upload_photo(seller, key) == photo, 'same Idempotency-Key must replay the stored response'
        for ref in (photo['ref'], photo['ref'].replace('.jpg', '-t.jpg')):
            status, headers = served(ref)
            assert status == 200 and headers['content-type'] == 'image/jpeg' and 'immutable' in headers['cache-control'], (ref, status, headers)
        print('PASS photo upload -> idempotent replay -> served immutable at /photos/', flush=True)
        id, trade = reserve(seller, buyer, 'complete', created, refs=(photo['ref'],))
        assert call('GET', '/api/v1/listings/' + id, token=buyer)['imageRefs'] == [photo['ref']]
        path = '/api/v1/trades/' + trade
        assert call('POST', path + '/payment-simulation', {}, buyer)['status'] == 'PAID_SIMULATED'
        call('POST', path + '/confirm-handover', {}, buyer)
        assert call('POST', path + '/confirm-handover', {}, seller)['status'] == 'COMPLETED'
        wait_listing(id, 'SOLD', buyer)
        print('PASS register/login -> create/publish -> offer/accept -> RESERVED -> payment -> handover x2 -> SOLD', flush=True)
        id, trade = reserve(seller, buyer, 'cancel', created)
        path = '/api/v1/trades/' + trade
        call('POST', path + '/payment-simulation', {}, buyer)
        cancelled = call('POST', path + '/cancel', {}, seller)
        assert cancelled['status'] == 'CANCELLED'
        assert cancelled['refundSimulation']['amountCents'] == cancelled['amountCents']
        wait_listing(id, 'AVAILABLE', buyer)
        print('PASS paid cancel -> full simulated refund -> AVAILABLE', flush=True)
    finally:
        failures = []
        for listing_id, owner in created:
            try:
                cleanup_listing(listing_id, owner)
            except (AssertionError, KeyError, ValueError, RuntimeError) as error:
                failures.append(listing_id)
                print(f'FAIL cleanup {listing_id}: {error}', file=sys.stderr)
        if failures:
            raise AssertionError('Cleanup failed for: ' + ', '.join(failures))


if __name__ == '__main__':
    try:
        main()
    except (AssertionError, KeyError, ValueError, RuntimeError) as error:
        print('FAIL:', error, file=sys.stderr)
        sys.exit(1)
