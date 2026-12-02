"""Governance configuration must preserve trust boundaries and memory caps."""
from pathlib import Path
import json
import os
import subprocess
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

    def test_edge_cidr_is_required_by_compose(self):
        root = Path(__file__).resolve().parents[1]
        result = subprocess.run(['docker', 'compose', '-f', str(root / 'compose.server-lite.yaml'),
                                 'config', '--no-env-resolution'],
                                env={**os.environ, 'MARKETPLACE_SECRETS': '/unused',
                                     'EDGE_NETWORK': 'test-edge', 'EDGE_CIDR': ''},
                                capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Set EDGE_CIDR', result.stderr)

    def test_sentinel_file_logs_cannot_fill_the_overlay(self):
        root = Path(__file__).resolve().parents[1]
        result = subprocess.run(['docker', 'compose', '-f', str(root / 'compose.server-lite.yaml'),
                                 'config', '--no-env-resolution', '--format', 'json'],
                                env={**os.environ, 'MARKETPLACE_SECRETS': '/unused',
                                     'EDGE_NETWORK': 'test-edge', 'EDGE_CIDR': '172.18.0.0/16'},
                                capture_output=True, text=True, check=True)
        services = json.loads(result.stdout)['services']
        for name in ['gateway', 'listing', 'trade']:
            options = services[name]['environment']['JAVA_TOOL_OPTIONS']
            self.assertIn('-Dcsp.sentinel.metric.flush.interval=0', options)
            self.assertIn('-Dcsp.sentinel.log.output.type=console', options)
            self.assertIn('-Dcsp.sentinel.log.dir=/run/sentinel', options)
            self.assertIn('-DJM.LOG.PATH=/run/sentinel', options)
            self.assertIn('/run/sentinel:rw,noexec,nosuid,size=1m,uid=10001,mode=0700',
                          services[name]['tmpfs'])
            self.assertEqual({'max-size': '10m', 'max-file': '3'}, services[name]['logging']['options'])
