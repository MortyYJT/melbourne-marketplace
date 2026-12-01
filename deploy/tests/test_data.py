"""Server-side secrets are generated once, privately, outside release bundles."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / 'init-secrets.sh'


class SecretsTest(unittest.TestCase):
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
                self.assertEqual(set(values), {'postgres.env', 'user.env', 'listing.env', 'user-private.pem', 'user-public.pem'})
                self.assertIn(values['listing.env'], values['postgres.env'])
                self.assertTrue(all(p.stat().st_mode & 0o777 == 0o600 for p in secret_dir.iterdir()))
                if attempt:
                    self.assertEqual(values, original)
                original = values

    def test_listing_secret_is_added_without_rotating_existing_database_passwords(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            fake = root / 'docker'
            fake.write_text('#!/bin/sh\nexit 0\n')
            fake.chmod(0o755)
            secret_dir = root / 'secrets'
            secret_dir.mkdir()
            original = b'POSTGRES_PASSWORD=admin-test-only\nUSER_DB_PASSWORD=user-test-only\n'
            (secret_dir / 'postgres.env').write_bytes(original)
            (secret_dir / 'postgres.env').chmod(0o600)
            env = {**os.environ, 'PATH': str(root) + ':' + os.environ['PATH']}
            subprocess.run(['sh', str(SCRIPT), str(secret_dir)], env=env, check=True, capture_output=True)
            self.assertTrue((secret_dir / 'postgres.env').read_bytes().startswith(original))
            self.assertIn((secret_dir / 'listing.env').read_bytes(), (secret_dir / 'postgres.env').read_bytes())
            self.assertEqual((secret_dir / 'user.env').read_bytes(), b'USER_DB_PASSWORD=user-test-only\n')


if __name__ == '__main__':
    unittest.main()
