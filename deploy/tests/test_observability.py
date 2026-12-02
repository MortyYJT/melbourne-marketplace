"""Server-lite must never inherit the opt-in local tracing exporter settings."""
import json
import os
from pathlib import Path
import subprocess
import unittest


class ObservabilitySafetyTests(unittest.TestCase):
    def test_tracing_off_caps_unchanged_and_no_observability_containers(self):
        config = Path(__file__).resolve().parents[1] / 'compose.server-lite.yaml'
        result = subprocess.run(['docker','compose','-f',str(config),'config','--no-env-resolution','--format','json'],
            env={**os.environ,'MARKETPLACE_SECRETS':'/unused','EDGE_NETWORK':'unused','EDGE_CIDR':'172.18.0.0/16'},capture_output=True,text=True,check=True)
        services = json.loads(result.stdout)['services']
        self.assertFalse({'jaeger','tempo','prometheus','grafana'} & set(services))
        for service in ['gateway','user','listing','trade']:
            env = services[service]['environment']
            self.assertEqual(env['MANAGEMENT_TRACING_ENABLED'],'false')
            self.assertEqual(env['MANAGEMENT_OTLP_TRACING_EXPORT_ENABLED'],'false')
            self.assertEqual(env['MANAGEMENT_TRACING_SAMPLING_PROBABILITY'],'0')
            self.assertEqual(int(services[service]['mem_limit']),384*1024*1024)
        self.assertEqual(sum(int(s['mem_limit']) for s in services.values()),2288*1024*1024)
