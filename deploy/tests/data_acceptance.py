"""Opt-in real Docker user-data checks; no SSH or non-local Docker endpoints."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time

REPO = Path(__file__).resolve().parents[2]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('bundle', type=Path, help='A bundle printed by ship.sh --prepare-only')
parser.add_argument('--baseline', action='store_true', help='Measure activation/auth only, before hardening')
args = parser.parse_args()
docker = shutil.which('docker')


def command(argv, env=None, check=True, cwd=None):
    result = subprocess.run(argv, env=env, cwd=cwd, capture_output=True, text=True)
    if check and result.returncode:
        raise RuntimeError(f'{argv[:4]} failed: {result.stdout[-2000:]}\n{result.stderr[-2000:]}')
    return result


context = os.environ.get('DOCKER_CONTEXT')
endpoint = (command([docker, 'context', 'inspect', context, '--format', '{{.Endpoints.docker.Host}}']).stdout.strip()
            if context else os.environ.get('DOCKER_HOST') or
            command([docker, 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}']).stdout.strip())
if not endpoint.startswith('unix://'):
    raise SystemExit('Only local Unix Docker endpoints are allowed')
root = Path(tempfile.mkdtemp(prefix='d02-data-', dir=REPO / 'deploy/prepared'))
project = 'd02-' + root.name[-8:]
edge = project + '-edge'
for kind in ['container', 'network', 'volume']:
    if command([docker, kind, 'ls', '-q', '--filter', 'label=com.docker.compose.project=' + project]).stdout.strip():
        raise SystemExit('Refusing collision with an existing project')
(root / '.staging').mkdir()
bin_dir = root / 'bin'
bin_dir.mkdir()
(bin_dir / 'free').write_text('#!/bin/sh\necho "local macOS memory reporting shim"\n')
(bin_dir / 'free').chmod(0o755)
# Inject only a candidate's health failure; builds, containers and rollback remain real.
(bin_dir / 'docker').write_text('''#!/usr/bin/env python3
import os, sys
if sys.argv[1]=='compose' and 'exec' in sys.argv and os.environ.get('RELEASE_ID')=='failed-c':
    print('{"status":"DOWN"}'); sys.exit(0)
os.execv(os.environ['REAL_DOCKER'], [os.environ['REAL_DOCKER'], *sys.argv[1:]])
''')
(bin_dir / 'docker').chmod(0o755)
env = {**os.environ, 'PATH': str(bin_dir) + ':' + os.environ['PATH'], 'REAL_DOCKER': docker,
       'DOCKER_HOST': endpoint, 'COMPOSE_PROJECT_NAME': project, 'EDGE_NETWORK': edge,
       'HEALTH_ATTEMPTS': '40', 'MARKETPLACE_SECRETS': str(root / 'secrets')}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def activate(bundle, name, success=True):
    stage = root / '.staging' / name
    shutil.copytree(bundle, stage)
    result = command(['sh', str(stage / 'deploy/deploy.sh')],
                     {**env, 'IMAGE_TAG': (stage / 'REVISION').read_text().strip()[:12],
                      'HEALTH_ATTEMPTS': '12' if not success else '40'}, check=False)
    (root / (name + '.log')).write_text(result.stdout + result.stderr)
    require((result.returncode == 0) == success, 'Unexpected activation result: ' + name)
    return (root / 'current').resolve()


def compose(release, *argv, check=True):
    return command([docker, 'compose', '-p', project, '-f', str(release / 'deploy/compose.server-lite.yaml'), *argv],
                   {**env, 'IMAGE_TAG': (release / 'REVISION').read_text().strip()[:12], 'RELEASE_ID': release.name}, check)


def api(release, path, data=None, token=None):
    argv = ['exec', '-T', 'web', 'wget', '-qO-', '--header', 'Content-Type: application/json']
    if data is not None:
        argv += ['--post-data', json.dumps(data)]
    if token:
        argv += ['--header', 'Authorization: Bearer ' + token]
    return json.loads(compose(release, *argv, 'http://localhost' + path).stdout)


def data_ids(release):
    return {service: compose(release, 'ps', '-q', service).stdout.strip() for service in ['postgres', 'redis']}


def volumes():
    return command([docker, 'volume', 'ls', '-q', '--filter', 'label=com.docker.compose.project=' + project]).stdout.split()


def auth(release):
    token = api(release, '/api/v1/auth/login', credentials)['accessToken']
    require(api(release, '/api/v1/users/me', token=token)['email'] == credentials['email'], 'Wrong account')


def memory(release):
    time.sleep(5)
    ids = compose(release, 'ps', '-q').stdout.split()
    stats = command([docker, 'stats', '--no-stream', '--format', '{{json .}}', *ids]).stdout
    (root / 'docker-stats.jsonl').write_text(stats)
    for row in stats.splitlines():
        item = json.loads(row)
        print(item['Name'], item['MemUsage'], flush=True)
    for service in ['user', 'gateway']:
        stat = compose(release, 'exec', '-T', service, 'cat', '/sys/fs/cgroup/memory.stat').stdout
        events = compose(release, 'exec', '-T', service, 'cat', '/sys/fs/cgroup/memory.events').stdout
        (root / (service + '-memory.stat')).write_text(stat)
        (root / (service + '-memory.events')).write_text(events)
        values = dict(line.split() for line in (stat + events).splitlines())
        print(service, {key: int(values[key]) for key in ['anon', 'file', 'oom_kill']}, flush=True)
        require(values['oom_kill'] == '0', service + ' had an OOM kill')


release = None
created_network = False
try:
    command([docker, 'network', 'create', edge])
    created_network = True
    env['EDGE_CIDR'] = command([docker, 'network', 'inspect', edge, '--format', '{{(index .IPAM.Config 0).Subnet}}']).stdout.strip()
    release = activate(args.bundle.resolve(), 'a')
    credentials = {'email': project + '@example.test', 'password': 'Test-password-42'}
    api(release, '/api/v1/auth/register', {**credentials, 'displayName': 'Local data test'})
    for _ in range(5):
        auth(release)
    print('Healthy activation; register and five login/me cycles through nginx PASS', flush=True)
    memory(release)
    if not args.baseline:
        mounts = json.loads(command([docker, 'inspect', '--format', '{{json .Mounts}}', data_ids(release)['postgres']]).stdout)
        init_mount = next(mount for mount in mounts if mount['Destination'] == '/docker-entrypoint-initdb.d/10-user.sh')
        (root / 'postgres-init-mount.json').write_text(json.dumps(init_mount, indent=2))
        source_path = init_mount['Source']
        # Docker Desktop may report the Linux VM's host-share prefix.
        if os.uname().sysname == 'Darwin' and source_path.startswith('/host_mnt/'):
            source_path = source_path[len('/host_mnt'):]
        require(Path(source_path).resolve() == root / 'postgres-init.sh' and not init_mount['RW'], 'Init mount is not stable/read-only')
        original_ids, original_volumes = data_ids(release), volumes()
        compose(release, 'exec', '-T', 'redis', 'redis-cli', 'SET', 'auth:deny:local-test', '1', 'EX', '900')
        require(activate(args.bundle.resolve(), 'same-current') == release, 'Current changed on retry')
        source = root / 'source'
        command(['git', 'clone', '--shared', '-q', str(REPO), str(source)])
        for name in ['b', 'c']:
            command(['git', '-c', 'user.name=MortyYJT', '-c', 'user.email=MortyYJT@users.noreply.github.com',
                     'commit', '--allow-empty', '-qm', 'local acceptance revision ' + name], cwd=source)
            prepared = command(['sh', 'deploy/ship.sh', '--prepare-only'], env, cwd=source).stdout
            bundle = Path(prepared.split('Prepared bundle: ')[1].strip())
            if name == 'b':
                activate(bundle, 'b')
                require(data_ids(release) == original_ids, 'Redeploy recreated data services')
                activate(args.bundle.resolve(), 'rollback-a')
                auth(release)
                print('A -> B -> registered rollback A preserved data containers and login PASS', flush=True)
            else:
                activate(bundle, 'failed-c', success=False)
                require('rollback=restored' in (root / 'attempts/failed-c.log').read_text(), 'Automatic rollback failed')
                failed = root / 'releases/failed-c'
                for path in failed.rglob('*'):
                    path.chmod(0o700 if path.is_dir() else 0o600)
                failed.chmod(0o700)
                shutil.rmtree(failed)
        require(data_ids(release) == original_ids and volumes() == original_volumes, 'Data identities changed')
        compose(release, 'restart', 'postgres')
        for _ in range(40):
            if compose(release, 'exec', '-T', 'postgres', 'pg_isready', '-h', '127.0.0.1', '-U', 'postgres', '-d', 'user_db', check=False).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError('PostgreSQL did not restart after removing the failed release')
        auth(release)
        require(compose(release, 'exec', '-T', 'redis', 'redis-cli', 'GET', 'auth:deny:local-test').stdout.strip() == '1', 'Redis key lost')
        require(data_ids(release) == original_ids and volumes() == original_volumes, 'Restart changed identities')
        print('Failed release deleted; PostgreSQL restart, auth, Redis key and volume/container identities PASS', flush=True)
    print('DATA ACCEPTANCE PASS; evidence:', root, flush=True)
finally:
    if release:
        compose(release, 'down', check=False)
    remaining = command([docker, 'ps', '-aq', '--filter', 'label=com.docker.compose.project=' + project]).stdout.split()
    if remaining:
        command([docker, 'rm', '-f', *remaining], check=False)
    for network in command([docker, 'network', 'ls', '-q', '--filter', 'label=com.docker.compose.project=' + project]).stdout.split():
        command([docker, 'network', 'rm', network], check=False)
    if created_network:
        command([docker, 'network', 'rm', edge], check=False)
    for volume in volumes():
        command([docker, 'volume', 'rm', volume], check=False)
    print('Owned local containers, networks and disposable test volumes removed', flush=True)
