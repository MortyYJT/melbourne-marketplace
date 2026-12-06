"""Release contracts using a real Git fixture; remote commands never contact a server."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[1]


def executable(path, text):
    path.write_text(text)
    path.chmod(0o755)


class ShippingTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.repo = self.root / 'repo'
        shutil.copytree(SOURCE, self.repo / 'deploy', ignore=shutil.ignore_patterns('jars', 'prepared', '__pycache__'))
        (self.repo / 'web').mkdir()
        (self.repo / 'web/index.html').write_text('tracked page')
        (self.repo / '.gitignore').write_text('target/\n.env\ndeploy/prepared/\n')
        executable(self.repo / 'mvnw', '''#!/bin/sh
printf '%s\\n' "$*" >> "$COMMAND_LOG"
[ "$*" = '-B -q -DskipTests clean package' ] || exit 9
for s in gateway user listing trade; do
 mkdir -p "marketplace-$s/target"
 printf 'tracked jar' > "marketplace-$s/target/marketplace-$s-0.1.0-SNAPSHOT.jar"
done
''')
        for args in [('init', '-q'), ('config', 'user.name', 'MortyYJT'),
                     ('config', 'user.email', 'MortyYJT@users.noreply.github.com'), ('add', '.'),
                     ('commit', '-qm', 'fixture')]:
            subprocess.run(['git', *args], cwd=self.repo, check=True)
        self.sha = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=self.repo, text=True).strip()
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.log = self.root / 'commands'
        self.env = {**os.environ, 'PATH': str(self.bin) + ':' + os.environ['PATH'],
                    'COMMAND_LOG': str(self.log), 'DEPLOY_HOST': 'test@example.invalid',
                    'EDGE_NETWORK': 'edge-test'}
        for name in ['rsync', 'ssh', 'sleep']:
            executable(self.bin / name, f'''#!/bin/sh
printf '{name}:%s\\n' "$*" >> "$COMMAND_LOG"
[ '{name}' != rsync ] || exit "${{RSYNC_RESULT:-0}}"
''')

    def ship(self, *args):
        return subprocess.run(['sh', 'deploy/ship.sh', *args], cwd=self.repo, env=self.env,
                              capture_output=True, text=True)

    def test_snapshot_ignores_dirty_untracked_and_ignored_files(self):
        (self.repo / 'web/index.html').write_text('dirty page')
        (self.repo / 'web/.env').write_text('secret')
        (self.repo / 'deploy/.env').write_text('secret')
        (self.repo / 'web/untracked.html').write_text('untracked')
        executable(self.repo / 'mvnw', '#!/bin/sh\nexit 99\n')
        result = self.ship('--prepare-only')
        self.assertEqual(result.returncode, 0, result.stderr)
        bundle = Path(result.stdout.split('Prepared bundle: ', 1)[1].strip())
        self.assertEqual((bundle / 'REVISION').read_text().strip(), self.sha)
        self.assertEqual((bundle / 'web/index.html').read_text(), 'tracked page')
        self.assertEqual((bundle / 'deploy/jars/marketplace-user.jar').read_text(), 'tracked jar')
        self.assertFalse(list(bundle.rglob('.env')))
        self.assertFalse((bundle / 'web/untracked.html').exists())
        self.assertEqual(self.log.read_text().splitlines(), ['-B -q -DskipTests clean package'])

    def test_same_revision_retry_has_fresh_private_destination(self):
        destinations = []
        for _ in range(2):
            result = self.ship()
            self.assertEqual(result.returncode, 0, result.stderr)
            lines = self.log.read_text().splitlines()
            transfer = [line for line in lines if line.startswith('rsync:')][-1]
            destinations.append(transfer.rsplit(' ', 1)[1])
            self.assertIn('--rsync-path', transfer)
            self.assertIn('mkdir -m 700', transfer)
            self.assertTrue(destinations[-1].startswith('test@example.invalid:marketplace/.staging/'))
            self.assertEqual([l.split(':', 1)[0] for l in lines[-3:]], ['rsync', 'sleep', 'ssh'])
            self.assertEqual(lines[-2], 'sleep:30')
        self.assertNotEqual(*destinations)
        self.assertTrue(all(self.sha[:12] in d for d in destinations))

    def test_prepared_bundle_includes_checksummed_listing_provisioner(self):
        result = self.ship('--prepare-only')
        self.assertEqual(result.returncode, 0, result.stderr)
        bundle = Path(result.stdout.split('Prepared bundle: ', 1)[1].strip())
        helper = bundle / 'deploy/provision-listing-db.sh'
        self.assertTrue(helper.is_file(), 'Listing database provisioner must be shipped')
        self.assertEqual(helper.read_bytes(), (self.repo / 'deploy/provision-listing-db.sh').read_bytes())
        checksum = hashlib.sha256(helper.read_bytes()).hexdigest()
        self.assertIn(checksum + '  deploy/provision-listing-db.sh', (bundle / 'SHA256SUMS').read_text().splitlines())

    def test_bundle_includes_checksummed_rocketmq_broker_config(self):
        result = self.ship('--prepare-only')
        self.assertEqual(result.returncode, 0, result.stderr)
        bundle = Path(result.stdout.split('Prepared bundle: ', 1)[1].strip())
        config = bundle / 'deploy/rocketmq-broker.conf'
        self.assertEqual(config.read_bytes(), (SOURCE / 'rocketmq-broker.conf').read_bytes())
        checksum = hashlib.sha256(config.read_bytes()).hexdigest()
        self.assertIn(checksum + '  deploy/rocketmq-broker.conf', (bundle / 'SHA256SUMS').read_text())

    def test_interrupted_transfer_never_activates(self):
        self.env['RSYNC_RESULT'] = '23'
        result = self.ship()
        self.assertEqual(result.returncode, 23)
        lines = self.log.read_text().splitlines()
        self.assertFalse(any(l.startswith(('ssh:', 'sleep:')) for l in lines))

    def local_receiver(self):
        server = self.root / 'server'
        server.mkdir()
        self.env.update(HOME=str(server), REAL_RSYNC=shutil.which('rsync', path=os.environ['PATH']))
        executable(self.bin / 'rsync', """#!/usr/bin/env python3
import os, pathlib, subprocess, sys, time
args=sys.argv[1:]
if os.environ.get('INTERRUPT_RSYNC') and '--server' not in args:
 p=subprocess.Popen([os.environ['REAL_RSYNC'],'--bwlimit=1',*args])
 for _ in range(500):
  if list(pathlib.Path(os.environ['HOME']).glob('marketplace/.staging/*/web/*')):break
  time.sleep(.01)
 else:p.terminate();p.wait();sys.exit(98)
 p.terminate();p.wait();sys.exit(23)
os.execv(os.environ['REAL_RSYNC'],[os.environ['REAL_RSYNC'],*args])
""")
        executable(self.bin / 'ssh', """#!/usr/bin/env python3
import os, subprocess, sys
command=' '.join(sys.argv[2:])
if 'exec rsync' in command:
 sys.exit(subprocess.run(['sh','-c',command]).returncode)
with open(os.environ['COMMAND_LOG'],'a') as f:f.write('activation-stub\\n')
""")
        return server

    @unittest.skipUnless(shutil.which('rsync'), 'rsync is required for local protocol tests')
    def test_real_rsync_uses_private_fresh_staging_and_never_copies_env(self):
        server = self.local_receiver()
        (self.repo / 'deploy/.env').write_text('must not transfer')
        destinations = []
        for _ in range(2):
            result = self.ship()
            self.assertEqual(result.returncode, 0, result.stderr)
            stages = list((server / 'marketplace/.staging').iterdir())
            destinations.append(len(stages))
            for stage in stages:
                self.assertEqual(stage.stat().st_mode & 0o777, 0o700)
                self.assertEqual((stage / 'REVISION').read_text().strip(), self.sha)
                self.assertFalse(list(stage.rglob('.env')))
        self.assertEqual(destinations, [1, 2])

    @unittest.skipUnless(shutil.which('rsync'), 'rsync is required for local protocol tests')
    def test_real_interrupted_rsync_leaves_live_files_untouched(self):
        server = self.local_receiver()
        live = server / 'marketplace/releases/live'
        live.mkdir(parents=True)
        (live / 'sentinel').write_text('previous release')
        (server / 'marketplace/current').symlink_to('releases/live')
        (self.repo / 'web/large.bin').write_bytes(os.urandom(65536))
        subprocess.run(['git','add','web/large.bin'],cwd=self.repo,check=True)
        subprocess.run(['git','commit','-qm','large transfer fixture'],cwd=self.repo,check=True)
        self.env['INTERRUPT_RSYNC'] = '1'
        result = self.ship()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((live / 'sentinel').read_text(), 'previous release')
        self.assertEqual(os.readlink(server / 'marketplace/current'), 'releases/live')
        self.assertNotIn('activation-stub', self.log.read_text())
        self.assertEqual(len(list((server / 'marketplace/.staging').iterdir())), 1)

    def test_unsafe_remote_paths_rejected_before_build(self):
        for path in ['~/marketplace', '../live', '/srv/demo space', '/srv/a;touch-x', 'a//b', '/']:
            with self.subTest(path=path):
                self.env['DEPLOY_DIR'] = path
                self.assertNotEqual(self.ship().returncode, 0)
                self.assertFalse(self.log.exists())


class ActivationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.addCleanup(self.make_writable)
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.env = {**os.environ, 'PATH': str(self.bin) + ':' + os.environ['PATH'],
                    'TEST_ROOT': str(self.root), 'EDGE_NETWORK': 'edge-test', 'HEALTH_ATTEMPTS': '2'}
        for name in ['free', 'sleep']:
            executable(self.bin / name, '#!/bin/sh\nexit 0\n')
        executable(self.bin / 'docker', '''#!/usr/bin/env python3
import json, os, pathlib, sys
root=pathlib.Path(os.environ['TEST_ROOT']); args=sys.argv[1:]
release=os.environ.get('RELEASE_ID',''); state=root/'active'
with (root/'docker-log').open('a') as f:f.write(json.dumps([release,args])+'\\n')
if args[:2]==['image','inspect']:
 import hashlib
 if args[2].startswith('nginx:') and os.environ.get('COLD_NGINX') and not (root/'nginx-ready').exists():sys.exit(1)
 print('sha256:'+hashlib.sha256(args[2].encode()).hexdigest());sys.exit(0)
if args[0]=='inspect':
 import hashlib
 active=state.read_text(); service=args[-1].split(':')[-1]
 tag=(root/'releases'/active/'REVISION').read_text().strip()[:12]
 image='nginx:test-pin' if service=='web' else 'marketplace/'+active+'/'+service+':'+tag
 if service in ['postgres','redis','cache-redis','rocketmq-namesrv','rocketmq-broker']:
  version=(root/'data-version').read_text() if (root/'data-version').exists() else 'old'
  image=('apache/rocketmq' if service.startswith('rocketmq-') else 'redis' if service=='cache-redis' else service)+':test-'+version
 print('sha256:'+hashlib.sha256(image.encode()).hexdigest());sys.exit(0)
if args[:2]==['network','inspect']:
 print(os.environ.get('TEST_EDGE_CIDR','172.18.0.0/16'));sys.exit(0)
if args[:2]==['network','ls']:
 if os.environ.get('UNMANAGED')=='network':print('unmanaged-network')
 sys.exit(0)
if args[0]=='images':
 for d in sorted((root/'releases').iterdir()) if (root/'releases').exists() else []:print('marketplace/'+d.name+'/gateway:'+(d/'REVISION').read_text().strip()[:12])
 sys.exit(0)
if args[0]!='compose':sys.exit(0)
assert args[args.index('-p')+1]=='marketplace'
assert os.environ['EDGE_CIDR']==os.environ.get('TEST_EDGE_CIDR','172.18.0.0/16')
operation=args[args.index('-f')+2]
fail=release==os.environ.get('FAIL_RELEASE')
if operation in ['build','ps'] and fail and os.environ.get('FAIL_PHASE')==operation:sys.exit(1)
if operation=='ps':
 if os.environ.get('UNMANAGED')=='stopped' and '-aq' in args:print('stopped-container')
 elif state.exists():print(state.read_text()+':'+args[-1] if args[-1] in ['gateway','user','listing','trade','web','postgres','redis','cache-redis','rocketmq-namesrv','rocketmq-broker'] else 'owned-container')
elif operation=='pull':(root/'nginx-ready').touch()
elif operation=='up':
 if args[-1]=='rocketmq-broker':sys.exit(1 if fail and os.environ.get('FAIL_PHASE')=='mq-ready' else 0)
 if args[-1]=='postgres':sys.exit(0)
 state.write_text(release)
 if fail and os.environ.get('FAIL_PHASE')=='up':sys.exit(1)
 if os.environ.get('ROLLBACK_FAIL') and not fail:sys.exit(1)
elif operation=='down':
 if state.exists():state.unlink()
elif operation=='exec':
 if 'updateTopic' in args:sys.exit(1 if fail and os.environ.get('FAIL_PHASE')=='mq-topic' else 0)
 if args[-3:]==['postgres','sh','-s']:
  (root/'provision-input').write_text(sys.stdin.read())
  if fail and os.environ.get('FAIL_PHASE')=='provision':sys.exit(1)
  sys.exit(0)
 print(json.dumps({'status':'DOWN' if fail and os.environ.get('FAIL_PHASE')=='health' else 'UP'}))
''')

    def make_writable(self):
        for path in self.root.rglob('*'):
            if not path.is_symlink():
                path.chmod(0o700 if path.is_dir() else 0o600)

    def stage(self, name, revision=None):
        stage = self.root / '.staging' / name
        (stage / 'deploy').mkdir(parents=True)
        shutil.copy(SOURCE / 'deploy.sh', stage / 'deploy/deploy.sh')
        (stage / 'deploy/compose.server-lite.yaml').write_text('    image: nginx:test-pin\n')
        (stage / 'web').mkdir()
        (stage / 'web/index.html').write_text('fixture web')
        (stage / 'REVISION').write_text((revision or 'a' * 40) + '\n')
        self.manifest(stage)
        return stage

    def manifest(self, stage):
        rows = []
        for path in sorted(stage.rglob('*')):
            if path.is_file() and path.name != 'SHA256SUMS':
                rows.append(hashlib.sha256(path.read_bytes()).hexdigest() + '  ' + str(path.relative_to(stage)))
        (stage / 'SHA256SUMS').write_text('\n'.join(sorted(rows)) + '\n')

    def data_stage(self, name, revision=None, version='old', listing_db=True):
        stage = self.stage(name, revision)
        config = stage / 'deploy/compose.server-lite.yaml'
        config.write_text(config.read_text() + f'  postgres:\n    image: postgres:test-{version}\n  redis:\n    image: redis:test-{version}\n  cache-redis:\n    image: redis:test-{version}\n')
        (stage / 'deploy/init-secrets.sh').write_text('#!/bin/sh\nexit 0\n')
        (stage / 'deploy/postgres-init.sh').write_text('original init script\n')
        if listing_db:
            config.write_text(config.read_text() + '  listing:\n    environment:\n      LISTING_DB_URL: jdbc:postgresql://postgres:5432/listing_db\n')
            (stage / 'deploy/provision-listing-db.sh').write_text('# fixture listing provisioning\n')
        self.manifest(stage)
        return stage

    def mq_stage(self, name, revision=None, version='old'):
        stage = self.data_stage(name, revision, version)
        config = stage / 'deploy/compose.server-lite.yaml'
        config.write_text(config.read_text() + f'  rocketmq-namesrv:\n    image: apache/rocketmq:test-{version}\n  rocketmq-broker:\n    image: apache/rocketmq:test-{version}\n')
        (stage / 'deploy/rocketmq-broker.conf').write_text('timerWheelEnable=true\n')
        self.manifest(stage)
        return stage

    def test_mq_inventory_readiness_and_topics_precede_apps_on_activation_and_retry(self):
        for attempt in ['a', 'retry']:
            log = self.root / 'docker-log'
            before = len(log.read_text().splitlines()) if log.exists() else 0
            result = self.activate(self.mq_stage(attempt))
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            new_calls = list(map(json.loads, log.read_text().splitlines()[before:]))
            calls = [args for release, args in new_calls if release == 'a']
            up = next(i for i,c in enumerate(calls) if 'up' in c and c[-1] == 'rocketmq-broker')
            self.assertIn('--wait', calls[up])
            topic_calls = [(i,c) for i,c in enumerate(calls) if 'updateTopic' in c]
            self.assertEqual(len(topic_calls), 3)
            self.assertEqual({c[c.index('-t')+1] for i,c in topic_calls}, {'trade_listing_tradability_v1','trade_lifecycle_v1','trade_expiration_v1'})
            apps = next(i for i,c in enumerate(calls) if 'up' in c and (c[-1] == 'trade' or c[-1] == 'never'))
            self.assertLess(up, min(i for i,c in topic_calls))
            self.assertLess(max(i for i,c in topic_calls[:3]), apps)
            images = dict(line.split() for line in (self.root / 'releases/a/IMAGE_IDS').read_text().splitlines())
            self.assertIn('rocketmq-namesrv', images)
            self.assertEqual(images['rocketmq-namesrv'], images['rocketmq-broker'])
            for i, call in topic_calls:
                self.assertTrue(any('-Xmx32m' in arg for arg in call))
            if attempt == 'a':
                for service in ['rocketmq-namesrv', 'rocketmq-broker']:
                    self.assertTrue(any(c[0] == 'inspect' and c[-1] == 'a:' + service for release, c in new_calls))

    def test_mq_startup_or_topic_failure_prevents_apps_and_restores_previous(self):
        self.assertEqual(self.activate(self.mq_stage('a')).returncode, 0)
        for phase in ['mq-ready', 'mq-topic']:
            candidate = 'b-' + phase
            self.env.update(FAIL_RELEASE=candidate, FAIL_PHASE=phase)
            result = self.activate(self.mq_stage(candidate, ('b' if phase == 'mq-ready' else 'c') * 40))
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(os.readlink(self.root / 'current'), 'releases/a')
            calls = [args for release,args in map(json.loads,(self.root / 'docker-log').read_text().splitlines()) if release == candidate]
            self.assertFalse(any('up' in c and c[-1] == 'never' for c in calls))
            self.assertIn('rollback=restored', (self.root / f'attempts/{candidate}.log').read_text())

    def test_app_only_rollback_keeps_newer_mq_infrastructure(self):
        self.assertEqual(self.activate(self.mq_stage('a')).returncode, 0)
        (self.root / 'data-version').write_text('new')
        self.assertEqual(self.activate(self.mq_stage('b', 'b'*40, 'new')).returncode, 0)
        result = self.activate(self.mq_stage('rollback-a'))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        calls = [args for release,args in map(json.loads,(self.root / 'docker-log').read_text().splitlines()) if release == 'a']
        self.assertIn('--no-recreate', [c for c in calls if 'up' in c and c[-1]=='rocketmq-broker'][-1])

    def test_cache_redis_uses_the_pinned_redis_image_in_release_inventory(self):
        result = self.activate(self.data_stage('a'))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        images = dict(line.split() for line in (self.root / 'releases/a/IMAGE_IDS').read_text().splitlines())
        self.assertIn('cache-redis', images)
        self.assertEqual(images['cache-redis'], images['redis'])

    def test_release_needing_listing_database_rejects_missing_provisioner(self):
        stage = self.data_stage('missing-helper')
        (stage / 'deploy/provision-listing-db.sh').unlink()
        self.manifest(stage)
        result = self.activate(stage)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Missing required listing database provisioning script', result.stdout + result.stderr)
        calls = [json.loads(line)[1] for line in (self.root / 'docker-log').read_text().splitlines()]
        self.assertFalse(any('up' in call for call in calls))

    def test_legacy_release_without_listing_database_skips_provisioning(self):
        result = self.activate(self.data_stage('legacy', listing_db=False))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        calls = [json.loads(line)[1] for line in (self.root / 'docker-log').read_text().splitlines()]
        self.assertFalse(any(call[-1] == 'postgres' and 'up' in call for call in calls))
        self.assertFalse((self.root / 'provision-input').exists())

    def test_listing_database_is_provisioned_before_apps_on_activation_and_retry(self):
        for name in ['a', 'retry-a']:
            start = len((self.root / 'docker-log').read_text().splitlines()) if (self.root / 'docker-log').exists() else 0
            result = self.activate(self.data_stage(name))
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            calls = [json.loads(line)[1] for line in (self.root / 'docker-log').read_text().splitlines()[start:]]
            wait = next(i for i, call in enumerate(calls) if call[-4:] == ['up', '-d', '--wait', 'postgres'])
            provision = next(i for i, call in enumerate(calls) if call[-5:] == ['exec', '-T', 'postgres', 'sh', '-s'])
            apps = next(i for i, call in enumerate(calls) if 'up' in call and call[-1] != 'postgres')
            self.assertLess(wait, provision)
            self.assertLess(provision, apps)
            self.assertEqual((self.root / 'provision-input').read_text(), '# fixture listing provisioning\n')

    def test_failed_listing_provisioning_never_activates_candidate_apps(self):
        self.assertEqual(self.activate(self.data_stage('a')).returncode, 0)
        self.env.update(FAIL_RELEASE='b', FAIL_PHASE='provision')
        result = self.activate(self.data_stage('b', 'b' * 40))
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(os.readlink(self.root / 'current'), 'releases/a')
        calls = [json.loads(line) for line in (self.root / 'docker-log').read_text().splitlines()]
        self.assertFalse(any(release == 'b' and 'up' in call and call[-1] != 'postgres' for release, call in calls))
        self.assertIn('rollback=restored', (self.root / 'attempts/b.log').read_text())

    def test_postgres_init_is_stable_and_written_once(self):
        self.assertEqual(self.activate(self.data_stage('a')).returncode, 0)
        self.assertEqual((self.root / 'postgres-init.sh').read_text(), 'original init script\n')
        candidate = self.data_stage('b', 'b' * 40)
        (candidate / 'deploy/postgres-init.sh').write_text('later init script\n')
        self.manifest(candidate)
        self.env.update(FAIL_RELEASE='b', FAIL_PHASE='health')
        self.assertNotEqual(self.activate(candidate).returncode, 0)
        self.assertEqual((self.root / 'postgres-init.sh').read_text(), 'original init script\n')

    def test_app_only_rollback_and_current_recovery_allow_newer_data_images(self):
        self.assertEqual(self.activate(self.data_stage('a')).returncode, 0)
        (self.root / 'data-version').write_text('new')
        self.assertEqual(self.activate(self.data_stage('b', 'b' * 40, 'new')).returncode, 0)
        for attempt in ['rollback-a', 'recover-a']:
            result = self.activate(self.data_stage(attempt))
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertEqual(os.readlink(self.root / 'current'), 'releases/a')
            self.assertEqual((self.root / 'data-version').read_text(), 'new')

    def test_automatic_rollback_allows_newer_data_images(self):
        self.assertEqual(self.activate(self.data_stage('a')).returncode, 0)
        (self.root / 'data-version').write_text('new')
        self.env.update(FAIL_RELEASE='b', FAIL_PHASE='health')
        self.assertNotEqual(self.activate(self.data_stage('b', 'b' * 40, 'new')).returncode, 0)
        self.assertIn('rollback=restored', (self.root / 'attempts/b.log').read_text())

    def test_only_current_and_previous_releases_stay_after_a_healthy_activation(self):
        for name in ['a', 'b', 'c']:
            result = self.activate(self.stage(name, name * 40))
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(sorted(p.name for p in (self.root / 'releases').iterdir()), ['b', 'c'])
        self.assertEqual(os.readlink(self.root / 'previous'), 'releases/b')
        self.assertFalse(os.path.lexists(self.root / 'revisions' / ('a' * 40)), 'the link to the removed release goes')
        self.assertTrue((self.root / 'revisions' / ('a' * 40 + '.payload')).exists(), 'the payload identity stays')
        removed = [args[1:] for _, args in map(json.loads, (self.root / 'docker-log').read_text().splitlines()) if args[0] == 'rmi']
        self.assertEqual(removed, [['marketplace/a/gateway:' + 'a' * 12]])
        self.assertIn('pruned=releases/a', (self.root / 'attempts/c.log').read_text())

    def activate(self, stage):
        return subprocess.run(['sh', str(stage / 'deploy/deploy.sh')], env={**self.env, 'IMAGE_TAG': (stage / 'REVISION').read_text().strip()[:12]},
                              capture_output=True, text=True)

    def test_invalid_edge_cidr_prevents_compose_activation(self):
        for i, cidr in enumerate(['', 'fd00::/64', '999.18.0.0/16', '172.18.0.0/33']):
            with self.subTest(cidr=cidr):
                self.env['TEST_EDGE_CIDR'] = cidr
                result = self.activate(self.stage('bad-cidr-' + str(i), str(i + 1) * 40))
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('Edge network must have an IPv4 CIDR', result.stdout + result.stderr)
        calls = [args for _, args in map(json.loads, (self.root / 'docker-log').read_text().splitlines())]
        self.assertFalse(any(args[0] == 'compose' for args in calls))

    def test_success_promotes_immutable_release_after_health(self):
        self.env['COLD_NGINX']='1'
        for name in ['first', 'second']:
            result = self.activate(self.stage(name, ('a' if name == 'first' else 'b') * 40))
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(os.readlink(self.root / 'current'), 'releases/second')
        self.assertEqual(os.readlink(self.root / 'previous'), 'releases/first')
        self.assertEqual((self.root / 'releases/first/web/index.html').read_text(), 'fixture web')
        self.assertEqual((self.root / 'releases/first/web/index.html').stat().st_mode & 0o222, 0)

    def test_failed_activation_restores_previous_deployment(self):
        self.assertEqual(self.activate(self.stage('first')).returncode, 0)
        for phase in ['up', 'health']:
            name = 'failed-' + phase
            self.env.update(FAIL_RELEASE=name, FAIL_PHASE=phase)
            result = self.activate(self.stage(name, ('b' if phase == 'up' else 'c') * 40))
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(os.readlink(self.root / 'current'), 'releases/first')
            self.assertEqual((self.root / 'active').read_text(), 'first')
            self.assertIn('rollback=restored', (self.root / 'attempts' / (name + '.log')).read_text())

    def test_first_failure_cleans_candidate_and_leaves_no_current(self):
        self.env.update(FAIL_RELEASE='first', FAIL_PHASE='health')
        self.assertNotEqual(self.activate(self.stage('first')).returncode, 0)
        self.assertFalse((self.root / 'current').exists())
        self.assertFalse((self.root / 'active').exists())
        self.assertIn('rollback=first-deploy-cleaned', (self.root / 'attempts/first.log').read_text())

    def test_successful_and_lost_ack_retries_preserve_original_rollback_release(self):
        self.assertEqual(self.activate(self.stage('a')).returncode, 0)
        self.assertEqual(self.activate(self.stage('b', 'b' * 40)).returncode, 0)
        for attempt in ['b-retry', 'b-lost-ack-retry']:
            result = self.activate(self.stage(attempt, 'b' * 40))
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertEqual(os.readlink(self.root / 'current'), 'releases/b')
            self.assertEqual(os.readlink(self.root / 'previous'), 'releases/a')
            self.assertEqual((self.root / 'active').read_text(), 'b')

    def test_same_revision_different_payload_is_rejected_without_live_changes(self):
        self.assertEqual(self.activate(self.stage('a')).returncode, 0)
        conflict = self.stage('conflict')
        (conflict / 'web/index.html').write_text('different payload')
        self.manifest(conflict)
        result = self.activate(conflict)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(os.readlink(self.root / 'current'), 'releases/a')
        self.assertEqual((self.root / 'active').read_text(), 'a')
        self.assertIn('revision-conflict', result.stdout)

    def test_retry_of_partial_activation_reuses_the_original_complete_candidate(self):
        self.assertEqual(self.activate(self.stage('a')).returncode, 0)
        self.env.update(FAIL_RELEASE='b', FAIL_PHASE='up')
        self.assertNotEqual(self.activate(self.stage('b', 'b' * 40)).returncode, 0)
        self.env.pop('FAIL_RELEASE')
        result = self.activate(self.stage('b-retry', 'b' * 40))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(os.readlink(self.root / 'current'), 'releases/b')
        self.assertEqual(os.readlink(self.root / 'previous'), 'releases/a')

    def test_inventory_failure_aborts_before_touching_an_unknown_deployment(self):
        self.env.update(FAIL_RELEASE='first', FAIL_PHASE='ps')
        result = self.activate(self.stage('first'))
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.root / 'active').exists())
        self.assertFalse((self.root / 'current').exists())
        calls=[json.loads(line)[1] for line in (self.root/'docker-log').read_text().splitlines()]
        self.assertFalse(any('up' in call or 'build' in call for call in calls))

    def test_registered_first_candidate_refuses_unmanaged_containers_and_networks(self):
        self.env.update(FAIL_RELEASE='first', FAIL_PHASE='health')
        self.assertNotEqual(self.activate(self.stage('first')).returncode, 0)
        for kind in ['stopped', 'network']:
            self.env['UNMANAGED'] = kind
            result = self.activate(self.stage('retry-' + kind))
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('unmanaged', result.stdout)

    def test_revision_registry_is_a_resolvable_link(self):
        self.assertEqual(self.activate(self.stage('a')).returncode, 0)
        self.assertEqual((self.root / 'revisions' / ('a'*40)).resolve(), (self.root / 'releases/a').resolve())

    def test_failed_build_also_rejects_a_conflicting_payload_retry(self):
        self.assertEqual(self.activate(self.stage('a')).returncode, 0)
        self.env.update(FAIL_RELEASE='b', FAIL_PHASE='build')
        self.assertNotEqual(self.activate(self.stage('b', 'b'*40)).returncode, 0)
        conflict = self.stage('b-conflict', 'b'*40)
        (conflict / 'web/index.html').write_text('different payload')
        self.manifest(conflict)
        result = self.activate(conflict)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('revision-conflict', result.stdout)
        self.assertEqual(os.readlink(self.root / 'current'), 'releases/a')

    def test_rollback_failure_is_recorded(self):
        self.assertEqual(self.activate(self.stage('first')).returncode, 0)
        self.env.update(FAIL_RELEASE='bad', FAIL_PHASE='up', ROLLBACK_FAIL='1')
        self.assertNotEqual(self.activate(self.stage('bad', 'b' * 40)).returncode, 0)
        self.assertIn('rollback=failed', (self.root / 'attempts/bad.log').read_text())

    def test_failed_rollback_then_documented_recovery_recreates_current(self):
        self.assertEqual(self.activate(self.stage('a')).returncode, 0)
        self.env.update(FAIL_RELEASE='b', FAIL_PHASE='up', ROLLBACK_FAIL='1')
        self.assertNotEqual(self.activate(self.stage('b', 'b'*40)).returncode, 0)
        self.env.pop('ROLLBACK_FAIL')
        (self.root / 'active').unlink()
        result = self.activate(self.stage('recover-a'))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual((self.root / 'active').read_text(), 'a')
        self.assertEqual(os.readlink(self.root / 'current'), 'releases/a')
        calls=[json.loads(line)[1] for line in (self.root/'docker-log').read_text().splitlines()]
        recovery_up=[call for call in calls if 'up' in call][-1]
        self.assertIn('--no-deps', recovery_up)
        self.assertEqual(recovery_up[-5:], ['web', 'gateway', 'user', 'listing', 'trade'])

    def test_incomplete_transfer_does_not_touch_live_release(self):
        self.assertEqual(self.activate(self.stage('first')).returncode, 0)
        stage = self.stage('broken')
        (stage / 'web/index.html').write_text('truncated upload')
        self.assertNotEqual(self.activate(stage).returncode, 0)
        self.assertEqual((self.root / 'active').read_text(), 'first')
        self.assertEqual(os.readlink(self.root / 'current'), 'releases/first')
        self.assertFalse((self.root / 'releases/broken').exists())


if __name__ == '__main__':
    unittest.main()
