"""Adapt the deployment topology for isolated, loopback-only local development."""
import json
import os
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parents[1]
state = root / 'scripts/target'
env = {**os.environ, 'MARKETPLACE_SECRETS': str(state / 'secrets'), 'EDGE_NETWORK': 'unused', 'RELEASE_ID': 'dev', 'IMAGE_TAG': 'local'}
result = subprocess.run(['docker','compose','-f',str(root/'deploy/compose.server-lite.yaml'),'config','--no-env-resolution','--format','json'],env=env,check=True,capture_output=True,text=True)
config = json.loads(result.stdout)
config.pop('name', None)
config['networks'] = {'backend': {'internal': True}, 'browser': {}}
for volume in config['volumes'].values():
    volume.pop('name', None)
for service in ['gateway','user','listing','trade']:
    config['services'][service]['build']['context'] = str(state / 'runtime')
config['services']['web']['networks'] = {'backend': {}, 'browser': {}}
port = int(os.environ.get('DEV_PORT', '8088'))
if not 1024 <= port <= 65535:
    raise ValueError('DEV_PORT must be 1024..65535')
config['services']['web']['ports'] = [{'target':80,'published':str(port),'host_ip':'127.0.0.1','protocol':'tcp'}]
(state / 'compose.json').write_text(json.dumps(config, indent=2))
