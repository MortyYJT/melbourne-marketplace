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
                self.assertEqual(set(values), {'postgres.env', 'user.env', 'user-private.pem', 'user-public.pem'})
                self.assertTrue(all(p.stat().st_mode & 0o777 == 0o600 for p in secret_dir.iterdir()))
                if attempt:
                    self.assertEqual(values, original)
                original = values


if __name__ == '__main__':
    unittest.main()
