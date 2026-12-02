"""Public-API demo flow. Requires only curl + Python; does not access service databases."""
import json
import subprocess
import sys
import time
import uuid

base = sys.argv[1].rstrip('/')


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


def account(role):
    email = f'demo-{role}-{uuid.uuid4().hex}@example.test'
    password = uuid.uuid4().hex
    call('POST', '/api/v1/auth/register', {'email': email, 'password': password, 'displayName': 'Demo ' + role}, expected=201)
    return call('POST', '/api/v1/auth/login', {'email': email, 'password': password})['accessToken']


def wait_listing(id, status, token):
    for attempt in range(60):
        view = call('GET', '/api/v1/listings/' + id, token=token)
        if view['status'] == status:
            return view
        time.sleep(1)
    raise AssertionError(f'Listing {id}: wanted {status}, last status {view["status"]}')


def reserve(seller, buyer, suffix):
    listing = call('POST', '/api/v1/listings', {'title': 'E2E desk ' + suffix, 'description': 'Portfolio demo; no real payment.',
        'category': 'furniture', 'condition': 'GOOD', 'priceCents': 12500, 'imageRefs': ['demo/desk.jpg'], 'suburb': 'Carlton'}, seller, 201)
    id = listing['id']
    call('POST', f'/api/v1/listings/{id}/publish', {'expectedContentVersion': listing['contentVersion']}, seller)
    wait_listing(id, 'AVAILABLE', buyer)
    offer = call('POST', f'/api/v1/listings/{id}/offers', {'amountCents': 12000}, buyer, 201)
    trade = call('POST', f'/api/v1/offers/{offer["id"]}/accept', {}, seller, 201)
    wait_listing(id, 'RESERVED', buyer)
    return id, trade['id']


def main():
    seller, buyer = account('seller'), account('buyer')
    id, trade = reserve(seller, buyer, 'complete')
    path = '/api/v1/trades/' + trade
    assert call('POST', path + '/payment-simulation', {}, buyer)['status'] == 'PAID_SIMULATED'
    call('POST', path + '/confirm-handover', {}, buyer)
    assert call('POST', path + '/confirm-handover', {}, seller)['status'] == 'COMPLETED'
    wait_listing(id, 'SOLD', buyer)
    print('PASS register/login -> create/publish -> offer/accept -> RESERVED -> payment -> handover x2 -> SOLD', flush=True)
    id, trade = reserve(seller, buyer, 'cancel')
    path = '/api/v1/trades/' + trade
    call('POST', path + '/payment-simulation', {}, buyer)
    cancelled = call('POST', path + '/cancel', {}, seller)
    assert cancelled['status'] == 'CANCELLED'
    assert cancelled['refundSimulation']['amountCents'] == cancelled['amountCents']
    wait_listing(id, 'AVAILABLE', buyer)
    print('PASS paid cancel -> full simulated refund -> AVAILABLE', flush=True)


if __name__ == '__main__':
    try:
        main()
    except (AssertionError, KeyError, ValueError, RuntimeError) as error:
        print('FAIL:', error, file=sys.stderr)
        sys.exit(1)
