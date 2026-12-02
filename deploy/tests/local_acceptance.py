"""Explicit local-only release exercise, isolated by a run-specific Compose project."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import uuid

REPO = Path.cwd()
DOCKER = shutil.which('docker')
RSYNC = shutil.which('rsync')
SERVICES = ['gateway', 'user', 'listing', 'trade']
NONCE = uuid.uuid4().hex[:8]
PROJECT = "d01b-test-" + NONCE
NGINX = next(line.split("image:",1)[1].strip() for line in (REPO/"deploy/compose.server-lite.yaml").read_text().splitlines() if line.strip().startswith("image: nginx:"))
CREATED_NETWORKS = []
ROOT = Path(tempfile.mkdtemp(prefix='d01b-ab-'))
SERVER = ROOT / 'server'
SOURCE = ROOT / 'source'
BIN = ROOT / 'bin'
EDGE = 'd01b-edge-' + NONCE
OTHER_NET = 'd01b-sibling-' + NONCE
PROXY = 'd01b-proxy-' + NONCE
SIBLING = 'd01b-sibling-' + NONCE
EVENTS = ROOT / 'events.jsonl'
for p in [SERVER, BIN]:
    p.mkdir()


def command(args, env=None, cwd=None, check=True):
    r = subprocess.run(args, env=env, cwd=cwd, text=True, capture_output=True)
    if check and r.returncode:
        raise RuntimeError(f'{args[:5]} failed ({r.returncode}):\n{r.stdout[-2500:]}\n{r.stderr[-2500:]}')
    return r


def docker(*args):
    return command([DOCKER, *args]).stdout.strip()


def executable(name, text):
    p = BIN / name
    p.write_text(text)
    p.chmod(0o755)


# Only a local Unix socket is accepted, even when Python assertions are disabled.
selected_context = os.environ.get('DOCKER_CONTEXT')
ENDPOINT = (docker('context','inspect',selected_context,'--format','{{.Endpoints.docker.Host}}')
            if selected_context else os.environ.get('DOCKER_HOST') or docker('context','inspect','--format','{{.Endpoints.docker.Host}}'))
if not ENDPOINT.startswith('unix://'):
    raise SystemExit('Local acceptance requires a local Unix Docker socket; refusing '+ENDPOINT)
if docker('ps','-aq','--filter','label=com.docker.compose.project='+PROJECT):
    raise SystemExit('Run-specific project already has containers; refusing to continue')
if docker('network','ls','-q','--filter','label=com.docker.compose.project='+PROJECT):
    raise SystemExit('Run-specific project already has networks; refusing to continue')
executable('free', '#!/bin/sh\nprintf "local macOS memory reporting shim\\n"\n')
executable('sleep', '''#!/bin/sh
if [ "$1" = 30 ]; then printf '{"kind":"sleep","seconds":30}\\n' >> "$EVENTS"; exit 0; fi
exec /bin/sleep "$@"
''')
executable('ssh', '''#!/usr/bin/env python3
import json, os, subprocess, sys
cmd=' '.join(sys.argv[2:]); receiver='exec rsync' in cmd
env={**os.environ,'HOME':os.environ['SERVER_HOME']}
r=subprocess.run(['sh','-c',cmd],env=env)
with open(os.environ['EVENTS'],'a') as f:f.write(json.dumps({'kind':'receiver' if receiver else 'activation','code':r.returncode,'lost_ack':bool(os.environ.get('DROP_ACK'))})+'\\n')
sys.exit(255 if not receiver and not r.returncode and os.environ.get('DROP_ACK') else r.returncode)
''')
executable('rsync', '''#!/usr/bin/env python3
import json, os, pathlib, subprocess, sys, time
args=sys.argv[1:]
if os.environ.get('INTERRUPT_TRANSFER') and '--server' not in args:
 p=subprocess.Popen([os.environ['REAL_RSYNC'],'--bwlimit=32',*args])
 revision=None
 for _ in range(1000):
  matches=list(pathlib.Path(os.environ['SERVER_HOME']).glob('marketplace/.staging/*/REVISION'))
  revision=next((x for x in matches if x.stat().st_size==41 and x.parent.name not in os.environ.get('OLD_STAGES','').split(',')),None)
  if revision:break
  time.sleep(.01)
 if revision is None:p.terminate();p.wait();sys.exit(98)
 p.terminate();p.wait()
 with open(os.environ['EVENTS'],'a') as f:f.write(json.dumps({'kind':'interrupted','completed_file':str(revision),'bytes':revision.stat().st_size})+'\\n')
 sys.exit(23)
os.execv(os.environ['REAL_RSYNC'],[os.environ['REAL_RSYNC'],*args])
''')
executable('docker', '''#!/usr/bin/env python3
import json, os, subprocess, sys
args=sys.argv[1:]
if args and args[0]=='compose' and ('-p' not in args or args[args.index('-p')+1]!=os.environ['COMPOSE_PROJECT_NAME']):
 sys.exit('Refusing Compose command outside this run-specific project')
if args and args[0]=='compose' and 'up' in args and os.environ.get('FAIL_RESTORE_TAG')==os.environ.get('IMAGE_TAG'):
 sys.exit(1)
if args and args[0]=='compose' and 'up' in args and os.environ.get('INJECT_PARTIAL_TAG')==os.environ.get('IMAGE_TAG'):
 r=subprocess.run([os.environ['REAL_DOCKER'],*args,'user'])
 ids=subprocess.check_output([os.environ['REAL_DOCKER'],'ps','-aq','--filter','label=com.docker.compose.project='+os.environ['COMPOSE_PROJECT_NAME']],text=True).split()
 data=json.loads(subprocess.check_output([os.environ['REAL_DOCKER'],'inspect',*ids]))
 with open(os.environ['EVENTS'],'a') as f:f.write(json.dumps({'kind':'partial-up','images':{x['Config']['Labels']['com.docker.compose.service']:x['Image'] for x in data}})+'\\n')
 sys.exit(1)
os.execv(os.environ['REAL_DOCKER'],[os.environ['REAL_DOCKER'],*args])
''')
ENV = {**os.environ, 'PATH': str(BIN) + ':' + os.environ['PATH'],
       'REAL_DOCKER': DOCKER, 'REAL_RSYNC': RSYNC, 'SERVER_HOME': str(SERVER),
       'DOCKER_CONFIG': str(Path.home()/'.docker'),
       'DOCKER_HOST': ENDPOINT, 'COMPOSE_PROJECT_NAME': PROJECT,
       'EVENTS': str(EVENTS), 'DEPLOY_HOST': 'local-fixture.invalid', 'EDGE_NETWORK': EDGE,
       'JAVA_HOME': str(Path.home() / '.local/jdks/temurin-21/Contents/Home'), 'HEALTH_ATTEMPTS': '12'}
ENV.pop('DEPLOY_DIR', None)
ENV.pop('DEPLOY_SSH_OPTS', None)


def git(*args):
    return command(['git', *args], cwd=SOURCE).stdout.strip()


def make_revision(base, label, phase=None):
    git('checkout', '-f', base)
    page = SOURCE / 'web/index.html'
    page.write_text(page.read_text() + '\n<!-- fixture release ' + label + ' -->\n')
    config = SOURCE / 'deploy/nginx.conf'
    config.write_text(config.read_text() + '\n# fixture release ' + label + '\n')
    if phase == 'build':
        p = SOURCE / 'deploy/Dockerfile.runtime'
        p.write_text(p.read_text() + '\nRUN exit 23\n')
    if phase == 'health':
        p = SOURCE / 'deploy/compose.server-lite.yaml'
        p.write_text(p.read_text().replace('USER_URL: http://user:8081', 'USER_URL: http://user:1'))
    git('add', 'web/index.html', 'deploy/nginx.conf', 'deploy/Dockerfile.runtime', 'deploy/compose.server-lite.yaml')
    git('commit', '-qm', 'local release fixture ' + label)
    return git('rev-parse', 'HEAD')


def ship(revision, expected=0, **extra):
    git('checkout', '-f', revision)
    # These local contaminants must never be archived or uploaded.
    (SOURCE / 'web/index.html').write_text('DIRTY PAGE MUST NOT SHIP')
    (SOURCE / 'web/.env').write_text('ignored-local-secret')
    (SOURCE / 'deploy/.env').write_text('ignored-local-secret')
    stages = SERVER / 'marketplace/.staging'
    old = ','.join(x.name for x in stages.iterdir()) if stages.exists() else ''
    env = {**ENV, 'OLD_STAGES': old, **extra}
    r = command(['sh', 'deploy/ship.sh'], env=env, cwd=SOURCE, check=False)
    (ROOT / ('ship-' + str(time.time_ns()) + '.log')).write_text(r.stdout + r.stderr)
    assert r.returncode == expected, (r.returncode, r.stdout[-3000:], r.stderr[-3000:])
    print('ship', revision[:12], 'exit', r.returncode, 'PASS', flush=True)


def release_root():
    return SERVER / 'marketplace'


def live_snapshot():
    root = release_root()
    current = os.readlink(root / 'current')
    release = root / current
    env = {**ENV, 'IMAGE_TAG': (release / 'REVISION').read_text().strip()[:12], 'RELEASE_ID': release.name}
    compose = [DOCKER, 'compose', '-p', PROJECT, '-f', str(release / 'deploy/compose.server-lite.yaml')]
    ids = command(compose + ['ps', '-q'], env=env).stdout.split()
    data = json.loads(docker('inspect', *ids))
    services = {x['Config']['Labels']['com.docker.compose.service']: x for x in data}
    assert set(services) == set(SERVICES + ['web'])
    expected = dict(line.split() for line in (release / 'IMAGE_IDS').read_text().splitlines())
    for service in SERVICES + ['web']:
        assert services[service]['Image'] == expected[service]
        tag = NGINX if service=='web' else f'marketplace/{release.name}/{service}:{env["IMAGE_TAG"]}'
        assert docker('image', 'inspect', tag, '--format', '{{.Id}}') == expected[service]
    mounts = {x['Destination']: x['Source'] for x in services['web']['Mounts']}
    assert Path(mounts['/usr/share/nginx/html']).resolve() == (release / 'web').resolve()
    assert Path(mounts['/etc/nginx/nginx.conf']).resolve() == (release / 'deploy/nginx.conf').resolve()
    body = command(compose + ['exec', '-T', 'web', 'wget', '-qO-', 'http://localhost/'], env=env).stdout
    assert body == (release / 'web/index.html').read_text()
    assert 'DIRTY PAGE' not in body
    health = json.loads(command(compose + ['exec', '-T', 'web', 'wget', '-qO-', 'http://localhost/api/v1/health'], env=env).stdout)
    assert health['status'] == 'UP' and all(x['status'] == 'UP' for x in health['services'].values())
    assert not list(release.rglob('.env'))
    revision=(release/'REVISION').read_text().strip()
    assert (root/'revisions'/revision).resolve()==release.resolve()
    return {'current': current, 'previous': os.readlink(root / 'previous') if (root / 'previous').is_symlink() else None,
            'containers': {s: (x['Id'], x['Image']) for s, x in services.items()},
            'mounts': mounts, 'body': body, 'nginx': (release / 'deploy/nginx.conf').read_text()}


def stable_outside():
    assert (SERVER / 'outside-sentinel').read_text() == 'outside'
    assert (release_root() / 'operator-sentinel').read_text() == 'operator'
    for name, identity in OUTSIDE.items():
        now = json.loads(docker('inspect', name))[0]
        assert now['Id'] == identity and now['State']['Running'] and now['RestartCount'] == 0
        assert docker('exec',name,'wget','-qO-','http://127.0.0.1/') == OUTSIDE_BYTES[name]
    assert docker('network', 'inspect', EDGE, '--format', '{{.Id}}') == EDGE_ID


def immutable_snapshot(release):
    return {str(p.relative_to(release)): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in release.rglob('*') if p.is_file()}


def checksum(stage):
    lines = []
    for p in [stage/'REVISION', *(stage/'deploy').rglob('*'), *(stage/'web').rglob('*')]:
        if p.is_file():
            lines.append(hashlib.sha256(p.read_bytes()).hexdigest() + '  ' + str(p.relative_to(stage)))
    (stage / 'SHA256SUMS').write_text('\n'.join(sorted(lines)) + '\n')


def manual_activate(release, name):
    stage = release_root() / '.staging' / name
    stage.mkdir(mode=0o700)
    for file in ['REVISION', 'SHA256SUMS']:
        shutil.copy(release / file, stage / file)
    for directory in ['deploy', 'web']:
        shutil.copytree(release / directory, stage / directory)
    env = {**ENV, 'IMAGE_TAG': (release / 'REVISION').read_text().strip()[:12]}
    r = command(['sh', str(stage / 'deploy/deploy.sh')], env=env)
    (ROOT / (name + '.log')).write_text(r.stdout + r.stderr)


OUTSIDE = {}
OUTSIDE_BYTES = {}
try:
    command(['git', 'clone', '--shared', '-q', str(REPO), str(SOURCE)])
    git('config', 'user.name', 'MortyYJT')
    git('config', 'user.email', 'MortyYJT@users.noreply.github.com')
    base = git('rev-parse', 'HEAD')
    a = make_revision(base, 'A')
    b = make_revision(base, 'B')
    c = make_revision(base, 'C-build-failure', 'build')
    d = make_revision(base, 'D-health-failure', 'health')
    e = make_revision(base, 'E-partial-up')
    docker('network', 'create', EDGE)
    CREATED_NETWORKS.append(EDGE)
    ENV['EDGE_CIDR'] = docker('network', 'inspect', EDGE, '--format', '{{(index .IPAM.Config 0).Subnet}}')
    EDGE_ID = docker('network', 'inspect', EDGE, '--format', '{{.Id}}')
    docker('network', 'create', OTHER_NET)
    CREATED_NETWORKS.append(OTHER_NET)
    docker('pull', NGINX)
    for name, network in [(PROXY, EDGE), (SIBLING, OTHER_NET)]:
        identity = docker('run', '-d', '--name', name, '--network', network,
                          '--label', 'com.docker.compose.project=' + name, NGINX)
        OUTSIDE[name] = identity
        for _ in range(20):
            try:
                OUTSIDE_BYTES[name] = docker('exec',name,'wget','-qO-','http://127.0.0.1/')
                break
            except RuntimeError:time.sleep(.2)
        else:raise RuntimeError('Outside fixture did not start')
    (SERVER / 'outside-sentinel').write_text('outside')
    release_root().mkdir()
    (release_root() / 'operator-sentinel').write_text('operator')
    ship(a)
    A = live_snapshot()
    a_release = release_root() / A['current']
    a_files = immutable_snapshot(a_release)
    (ROOT/'snapshot-a.json').write_text(json.dumps(A,indent=2))
    print('A tracked payload, mounts, served bytes and all four image IDs verified', flush=True)
    ship(b, expected=23, INTERRUPT_TRANSFER='1')
    assert live_snapshot() == A
    assert immutable_snapshot(a_release) == a_files
    stable_outside()
    print('Interrupted real rsync after completed REVISION: A assets/config/images/pointers unchanged; outside sentinels intact', flush=True)
    ship(b)
    B = live_snapshot()
    b_release = release_root() / B['current']
    b_files = immutable_snapshot(b_release)
    (ROOT/'snapshot-b.json').write_text(json.dumps(B,indent=2))
    assert B['previous'] == A['current']
    for label, extra, code in [('successful retry', {}, 0), ('lost ack', {'DROP_ACK':'1'}, 255), ('lost-ack retry', {}, 0)]:
        ship(b, expected=code, **extra)
        assert live_snapshot() == B
        assert immutable_snapshot(a_release) == a_files and immutable_snapshot(b_release) == b_files
        stable_outside()
        print(label + ': canonical B containers/mounts/images unchanged; rollback A preserved', flush=True)
    conflict = release_root() / '.staging/conflicting-b'
    conflict.mkdir(mode=0o700)
    for file in ['REVISION','SHA256SUMS']:
        shutil.copy(b_release / file, conflict / file)
    for directory in ['deploy','web']:
        shutil.copytree(b_release / directory, conflict / directory)
    # Copies came from a read-only release; only the disposable candidate becomes writable.
    for p in conflict.rglob('*'):
        if not p.is_symlink():p.chmod(0o755 if p.is_dir() else 0o644)
    (conflict / 'web/index.html').write_text('same SHA, different payload')
    checksum(conflict)
    r = command(['sh',str(conflict/'deploy/deploy.sh')],env={**ENV,'IMAGE_TAG':b[:12]},check=False)
    assert r.returncode and 'revision-conflict' in r.stdout
    assert live_snapshot() == B
    print('Same-SHA conflicting payload rejected without live changes',flush=True)
    manual_activate(a_release,'documented-rollback-a')
    A_restored = live_snapshot()
    assert A_restored['current'] == A['current'] and A_restored['previous'] == B['current']
    assert A_restored['body'] == A['body'] and A_restored['nginx'] == A['nginx']
    assert {s:x[1] for s,x in A_restored['containers'].items() if s!='web'} == {s:x[1] for s,x in A['containers'].items() if s!='web'}
    stable_outside()
    print('Documented A -> B -> rollback: all A images, mounts, served bytes, nginx and health restored',flush=True)
    for revision, extra, label in [(c,{},'real Docker build failure'),(d,{},'real DOWN health gate'),(e,{'INJECT_PARTIAL_TAG':e[:12]},'partial up after replacing user only')]:
        ship(revision,expected=1,**extra)
        restored = live_snapshot()
        assert restored['current'] == A_restored['current'] and restored['previous'] == A_restored['previous']
        assert restored['body'] == A['body'] and restored['nginx'] == A['nginx'] and restored['mounts'] == A['mounts']
        assert {s:x[1] for s,x in restored['containers'].items() if s!='web'} == {s:x[1] for s,x in A['containers'].items() if s!='web'}
        assert immutable_snapshot(a_release)==a_files and immutable_snapshot(b_release)==b_files
        stable_outside()
        print(label+': all four A image IDs, web/nginx, health and pointers recovered; proxy/sibling intact',flush=True)
        if revision==c:
            # A failed build must still bind the uploaded revision to one payload.
            original=next(x for x in (release_root()/'.staging').iterdir() if (x/'REVISION').read_text().strip()==c)
            altered=release_root()/'.staging/conflicting-build-retry'
            shutil.copytree(original,altered)
            (altered/'web/index.html').write_text('conflicting bytes after failed build')
            checksum(altered)
            rejected=command(['sh',str(altered/'deploy/deploy.sh')],env={**ENV,'IMAGE_TAG':c[:12]},check=False)
            assert rejected.returncode and 'revision-conflict' in rejected.stdout
            assert live_snapshot()['current']==A['current']
            print('Failed-build same-SHA conflicting retry rejected before rebuilding',flush=True)
    # Leave A missing/partial after a forced failed rollback, then use the documented recovery.
    ship(e,expected=1,INJECT_PARTIAL_TAG=e[:12],FAIL_RESTORE_TAG=a[:12])
    if not any('rollback=failed' in path.read_text() for path in (release_root()/'attempts').iterdir()):
        raise RuntimeError('Failed rollback was not recorded')
    manual_activate(a_release,'recovery-after-failed-rollback')
    recovered=live_snapshot()
    assert recovered['current']==A_restored['current'] and recovered['previous']==A_restored['previous']
    assert recovered['body']==A['body'] and recovered['mounts']==A['mounts']
    assert {s:x[1] for s,x in recovered['containers'].items()}=={s:x[1] for s,x in A['containers'].items()}
    stable_outside()
    print('Failed automatic rollback -> documented same-current A recovery: five running image IDs, mounts and health restored; previous intact',flush=True)
    # Real first-deployment health failure, after taking down only our marketplace fixture.
    final_release=release_root()/os.readlink(release_root()/'current')
    final_env={**ENV,'IMAGE_TAG':a[:12],'RELEASE_ID':final_release.name}
    command([DOCKER,'compose','-p',PROJECT,'-f',str(final_release/'deploy/compose.server-lite.yaml'),'down'],env=final_env)
    ship(d,expected=1,DEPLOY_DIR='marketplace-first')
    first=SERVER/'marketplace-first'
    assert not (first/'current').exists()
    assert any('rollback=first-deploy-cleaned' in f.read_text() for f in (first/'attempts').iterdir())
    if docker('ps','-aq','--filter','label=com.docker.compose.project='+PROJECT):
        raise RuntimeError('First-deployment failure left this run’s containers behind')
    stable_outside()
    print('Real first deployment health failure: no current pointer or owned containers; outside fixtures preserved',flush=True)
    print('LOCAL A/B ACCEPTANCE PASS. Evidence directory:',ROOT,flush=True)
finally:
    # No cleanup runs against resources that existed before this fixture.
    current = release_root() / 'current'
    if current.is_symlink():
        release=release_root()/os.readlink(current)
        env={**ENV,'IMAGE_TAG':(release/'REVISION').read_text().strip()[:12],'RELEASE_ID':release.name}
        command([DOCKER,'compose','-p',PROJECT,'-f',str(release/'deploy/compose.server-lite.yaml'),'down'],env=env,check=False)
    for name in OUTSIDE:
        command([DOCKER,'rm','-f',name],check=False)
    remaining=docker('ps','-aq','--filter','label=com.docker.compose.project='+PROJECT).split()
    if remaining:command([DOCKER,'rm','-f',*remaining],check=False)
    for network in docker('network','ls','-q','--filter','label=com.docker.compose.project='+PROJECT).split():
        command([DOCKER,'network','rm',network],check=False)
    for network in CREATED_NETWORKS:
        command([DOCKER,'network','rm',network],check=False)
    print('Owned containers and networks torn down; evidence retained at',ROOT,flush=True)
