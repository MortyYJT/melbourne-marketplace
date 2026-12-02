"""Cheap canonical Compose checks: no daemon or server connection required."""
import json
import os
from pathlib import Path
import subprocess
import unittest

DEPLOY = Path(__file__).resolve().parents[1]


class MqComposeTests(unittest.TestCase):
    def test_mq_is_always_enabled_private_pinned_and_bounded(self):
        result = subprocess.run(['docker', 'compose', '-f', str(DEPLOY / 'compose.server-lite.yaml'),
                                 'config', '--no-env-resolution', '--format', 'json'],
                                env={**os.environ, 'MARKETPLACE_SECRETS': '/unused', 'EDGE_NETWORK': 'test-edge', 'EDGE_CIDR': '172.18.0.0/16'},
                                capture_output=True, text=True, check=True)
        services = json.loads(result.stdout)['services']
        image = 'apache/rocketmq:5.3.2@sha256:4a80ff5cd4b0a3d3ef6dc338ce2028a85bd995648cb3aa5c3e753746d2dbc587'
        for name, limit in [('rocketmq-namesrv', 160), ('rocketmq-broker', 384)]:
            service = services[name]
            self.assertEqual(service['image'], image)
            self.assertFalse(service.get('profiles'))
            self.assertFalse(service.get('ports'))
            self.assertEqual(set(service['networks']), {'backend'})
            self.assertEqual(int(service['mem_limit']), limit * 1024 * 1024)
            self.assertIn('healthcheck', service)
        for name in ['listing', 'trade']:
            self.assertEqual(services[name]['environment']['MARKETPLACE_MQ_ENABLED'], 'true')
            self.assertEqual(services[name]['environment']['ROCKETMQ_NAMESRV'], 'rocketmq-namesrv:9876')
            self.assertEqual(services[name]['depends_on']['rocketmq-broker']['condition'], 'service_healthy')
