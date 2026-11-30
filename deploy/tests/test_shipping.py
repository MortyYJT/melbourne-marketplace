"""Shipping contract checks; every network command is replaced by a local stub."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[1]


class ShippingTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / 'deploy').mkdir()
        (self.root / 'web').mkdir()
        shutil.copy(SOURCE / 'ship.sh', self.root / 'deploy/ship.sh')
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.log = self.root / 'commands.log'
        self.env = {
            **os.environ, 'PATH': str(self.bin) + ':' + os.environ['PATH'],
            'COMMAND_LOG': str(self.log), 'DEPLOY_HOST': 'test@example.invalid',
            'DEPLOY_DIR': '/srv/demo space', 'DEPLOY_SSH_OPTS': '-i ~/.ssh/test -o IdentitiesOnly=yes',
            'EDGE_NETWORK': 'edge-test',
        }
        self.executable(self.root / 'mvnw', '''#!/bin/sh
printf 'maven:%s\\n' "$*" >> "$COMMAND_LOG"
for service in gateway user listing trade; do
    mkdir -p "marketplace-$service/target"
    printf '%s' "$service" > "marketplace-$service/target/marketplace-$service-0.1.0-SNAPSHOT.jar"
done
''')
        for name in ['rsync', 'ssh', 'sleep']:
            self.executable(self.bin / name, f'''#!/bin/sh
printf '{name}:' >> "$COMMAND_LOG"
printf '<%s>' "$@" >> "$COMMAND_LOG"
printf '\\n' >> "$COMMAND_LOG"
''')
        self.executable(self.bin / 'git', '#!/bin/sh\nprintf "0123456789ab\\n"\n')

    def executable(self, path, text):
        path.write_text(text)
        path.chmod(0o755)

    def run_ship(self, *args):
        return subprocess.run(['sh', 'deploy/ship.sh', *args], cwd=self.root,
                              env=self.env, capture_output=True, text=True)

    def test_prepare_only_packages_four_jars_without_network_or_sleep(self):
        self.env.pop('DEPLOY_HOST')
        self.env.pop('EDGE_NETWORK')
        result = self.run_ship('--prepare-only')
        self.assertEqual(result.returncode, 0, result.stderr)
        commands = self.log.read_text().splitlines()
        self.assertEqual(commands, ['maven:-B -q -DskipTests package'])
        for service in ['gateway', 'user', 'listing', 'trade']:
            self.assertEqual((self.root / f'deploy/jars/marketplace-{service}.jar').read_text(), service)

    def test_shipping_uses_one_transfer_then_thirty_seconds_then_one_ssh(self):
        result = self.run_ship()
        self.assertEqual(result.returncode, 0, result.stderr)
        commands = self.log.read_text().splitlines()
        self.assertEqual([line.split(':', 1)[0] for line in commands], ['maven', 'rsync', 'sleep', 'ssh'])
        self.assertIn('<-az><--delete>', commands[1])
        self.assertIn('<deploy><web>', commands[1])
        self.assertIn('test@example.invalid:', commands[1])
        self.assertIn('-i ~/.ssh/test -o IdentitiesOnly=yes', commands[1])
        self.assertEqual(commands[2], 'sleep:<30>')
        self.assertIn('0123456789ab', commands[3])
        self.assertIn('edge-test', commands[3])
        self.assertIn('deploy/deploy.sh', commands[3])
        # Execute only the remote command against a local fake deploy script to check shell quoting.
        remote = commands[3].split('><test@example.invalid><', 1)[1][:-1]
        target = self.root / 'remote space'
        (target / 'deploy').mkdir(parents=True)
        self.executable(target / 'deploy/deploy.sh', '#!/bin/sh\nprintf "%s|%s" "$IMAGE_TAG" "$EDGE_NETWORK"\n')
        remote = remote.replace('/srv/demo space', str(target))
        check = subprocess.run(['sh', '-c', remote], capture_output=True, text=True)
        self.assertEqual(check.returncode, 0, check.stderr)
        self.assertEqual(check.stdout, '0123456789ab|edge-test')

    def test_default_destination_expands_home_on_the_remote_side(self):
        self.env.pop('DEPLOY_DIR')
        result = self.run_ship()
        self.assertEqual(result.returncode, 0, result.stderr)
        commands = self.log.read_text().splitlines()
        self.assertIn('"$HOME"/', commands[1])
        remote = commands[3].split('><test@example.invalid><', 1)[1][:-1]
        home = self.root / 'remote home'
        (home / 'marketplace/deploy').mkdir(parents=True)
        self.executable(home / 'marketplace/deploy/deploy.sh', '#!/bin/sh\nprintf "remote home reached"\n')
        check = subprocess.run(['sh', '-c', remote], env={**os.environ, 'HOME': str(home)},
                               capture_output=True, text=True)
        self.assertEqual(check.returncode, 0, check.stderr)
        self.assertEqual(check.stdout, 'remote home reached')

    def test_missing_host_fails_before_packaging_or_network(self):
        self.env.pop('DEPLOY_HOST')
        self.assertNotEqual(self.run_ship().returncode, 0)
        self.assertFalse(self.log.exists())


if __name__ == '__main__':
    unittest.main()
