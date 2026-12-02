"""Governance configuration must preserve trust boundaries and memory caps."""
from pathlib import Path
import unittest

class GovernanceTests(unittest.TestCase):
    def test_real_client_ip_is_not_caddys_appended_ip(self):
        root=Path(__file__).resolve().parents[1]
        nginx=(root/'nginx.conf').read_text()
        self.assertIn('set_real_ip_from ${EDGE_CIDR};',nginx)
        self.assertIn('real_ip_header X-Forwarded-For;',nginx)
        self.assertIn('proxy_set_header X-Forwarded-For $remote_addr;',nginx)
        self.assertNotIn('$proxy_add_x_forwarded_for',nginx)
        self.assertNotIn('set_real_ip_from 0.0.0.0/0',nginx)
        self.assertIn('docker network inspect "$release_edge"', (root/'deploy.sh').read_text())
        compose=(root/'compose.server-lite.yaml').read_text()
        self.assertIn('NGINX_ENVSUBST_FILTER:',compose)
        self.assertIn('LIMITER_REDIS_ADDRESS: redis://cache-redis:6379',compose)
        self.assertIn("TRUST_PROXY: 'true'",compose)
