"""Adapt the deployment topology for isolated, loopback-only local development."""
import json
import os
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parents[1]
state = root / 'scripts/target'
env = {**os.environ, 'MARKETPLACE_SECRETS': str(state / 'secrets'), 'EDGE_NETWORK': 'unused', 'RELEASE_ID': 'dev', 'IMAGE_TAG': 'local', 'EDGE_CIDR': '127.0.0.1/32'}
result = subprocess.run(['docker','compose','-f',str(root/'deploy/compose.server-lite.yaml'),'config','--no-env-resolution','--format','json'],env=env,check=True,capture_output=True,text=True)
config = json.loads(result.stdout)
config.pop('name', None)
config['networks'] = {'backend': {'internal': True}, 'browser': {}}
for volume in config['volumes'].values():
    volume.pop('name', None)
for service in ['gateway','user','listing','trade']:
    config['services'][service]['build']['context'] = str(state / 'runtime')
# Observability is opt-in and local; explicitly override server-lite's disabled flags.
if os.environ.get('OBS_ENABLED') == 'true':
    for service in ['gateway','user','listing','trade']:
        config['services'][service]['environment'].update({
            'MANAGEMENT_TRACING_ENABLED':'true',
            'MANAGEMENT_OTLP_TRACING_EXPORT_ENABLED':'true',
            'MANAGEMENT_TRACING_SAMPLING_PROBABILITY':'1',
            'OTEL_EXPORTER_OTLP_TRACES_ENDPOINT':'http://jaeger:4318/v1/traces',
            'OBS_HISTOGRAMS':'true'})
config['services']['web']['networks'] = {'backend': {}, 'browser': {}}
port = int(os.environ.get('DEV_PORT', '8088'))
if not 1024 <= port <= 65535:
    raise ValueError('DEV_PORT must be 1024..65535')
config['services']['web']['ports'] = [{'target':80,'published':str(port),'host_ip':'127.0.0.1','protocol':'tcp'}]
(state / 'compose.json').write_text(json.dumps(config, indent=2))
