"""Server-side secrets are generated once, privately, outside release bundles."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / 'init-secrets.sh'
PROVISION = SCRIPT.parent / 'provision-listing-db.sh'


class SecretsTest(unittest.TestCase):
    def test_provisioning_keeps_password_out_of_psql_arguments_and_input(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            fake = root / 'psql'
            fake.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$PSQL_ARGS_FILE"\ncat > "$PSQL_INPUT_FILE"\n')
            fake.chmod(0o755)
            password = "listing'test-password"
            trade_password = "trade'test-password"
            env = {**os.environ, 'PATH': str(root) + ':' + os.environ['PATH'],
                   'POSTGRES_USER': 'postgres', 'LISTING_DB_PASSWORD': password,
                   'TRADE_DB_PASSWORD': trade_password,
                   'PSQL_ARGS_FILE': str(root / 'args'), 'PSQL_INPUT_FILE': str(root / 'input')}
            result = subprocess.run(['sh', str(PROVISION)], env=env, check=True, capture_output=True, text=True)
            self.assertNotIn(password, (root / 'args').read_text())
            self.assertNotIn(password, (root / 'input').read_text())
            self.assertNotIn(password, result.stdout + result.stderr)
            self.assertNotIn(trade_password, (root / 'args').read_text())
            self.assertNotIn(trade_password, (root / 'input').read_text())
            self.assertNotIn(trade_password, result.stdout + result.stderr)

    def test_secrets_are_private_and_reused(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            fake = root / 'docker'
            fake.write_text('#!/bin/sh\nexit 0\n')
            fake.chmod(0o755)
            env = {**os.environ, 'PATH': str(root) + ':' + os.environ['PATH']}
            secret_dir = root / 'secrets'
            for attempt in range(2):
                subprocess.run(['sh', str(SCRIPT), str(secret_dir)], env=env, check=True, capture_output=True)
                values = {p.name: p.read_bytes() for p in secret_dir.iterdir()}
                self.assertEqual(set(values), {'postgres.env', 'user.env', 'listing.env', 'trade.env', 'internal.env', 'user-private.pem', 'user-public.pem'})
                self.assertIn(values['listing.env'], values['postgres.env'])
                self.assertIn(values['trade.env'], values['postgres.env'])
                self.assertTrue(values['internal.env'].startswith(b'MARKETPLACE_INTERNAL_TOKEN='))
                self.assertTrue(all(p.stat().st_mode & 0o777 == 0o600 for p in secret_dir.iterdir()))
                if attempt:
                    self.assertEqual(values, original)
                original = values

    def test_trade_secret_is_added_without_rotating_existing_database_passwords(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            fake = root / 'docker'
            fake.write_text('#!/bin/sh\nexit 0\n')
            fake.chmod(0o755)
            secret_dir = root / 'secrets'
            secret_dir.mkdir()
            original = b'POSTGRES_PASSWORD=admin-test-only\nUSER_DB_PASSWORD=user-test-only\nLISTING_DB_PASSWORD=listing-test-only\n'
            (secret_dir / 'postgres.env').write_bytes(original)
            (secret_dir / 'postgres.env').chmod(0o600)
            env = {**os.environ, 'PATH': str(root) + ':' + os.environ['PATH']}
            subprocess.run(['sh', str(SCRIPT), str(secret_dir)], env=env, check=True, capture_output=True)
            self.assertTrue((secret_dir / 'postgres.env').read_bytes().startswith(original))
            self.assertEqual((secret_dir / 'listing.env').read_bytes(), b'LISTING_DB_PASSWORD=listing-test-only\n')
            self.assertIn((secret_dir / 'trade.env').read_bytes(), (secret_dir / 'postgres.env').read_bytes())
            self.assertEqual((secret_dir / 'user.env').read_bytes(), b'USER_DB_PASSWORD=user-test-only\n')


if __name__ == '__main__':
    unittest.main()
