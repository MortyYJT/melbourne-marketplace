#!/usr/bin/env python3
"""Measure local packaged service startup; see docs/experiments/m5-02-startup-memory.md."""
import csv
import os
import pathlib
import re
import socket
import subprocess
import sys
import time
import urllib.request

root = pathlib.Path(__file__).resolve().parent.parent
phase = sys.argv[1]
java = pathlib.Path(os.environ['JAVA_HOME']) / 'bin'
out = root / 'target/m5-memory'
out.mkdir(parents=True, exist_ok=True)


def command(*args):
    return subprocess.check_output(args, text=True).strip()


pgport = command('docker', 'port', 'm5-memory-pg', '5432/tcp').split(':')[-1]
redisport = command('docker', 'port', 'm5-memory-redis', '6379/tcp').split(':')[-1]
for database in ['listing_db', 'trade_db']:
    exists = command('docker', 'exec', 'm5-memory-pg', 'psql', '-U', 'postgres', '-Atc',
                     f"SELECT 1 FROM pg_database WHERE datname='{database}'")
    if not exists:
        command('docker', 'exec', 'm5-memory-pg', 'psql', '-U', 'postgres', '-c',
                f'CREATE DATABASE {database}')

with (out / (phase + '.csv')).open('w') as csvfile:
    writer = csv.writer(csvfile, lineterminator='\n')
    writer.writerow(['phase', 'module', 'repeat', 'heap_used_kib', 'metaspace_used_kib', 'startup_ms'])
    for module in ['gateway', 'listing', 'trade']:
        jar_directory = out / 'baseline' if phase == 'baseline' else root / f'marketplace-{module}/target'
        jar = next(jar_directory.glob(f'marketplace-{module}-[0-9]*.jar'))
        for repeat in range(1, 4):
            with socket.socket() as free:
                free.bind(('127.0.0.1', 0))
                port = free.getsockname()[1]
            env = os.environ.copy()
            env.update({
                'MARKETPLACE_MQ_ENABLED': 'false', 'GOVERNANCE_ENABLED': 'true',
                'MARKETPLACE_INTERNAL_TOKEN': 'memory-test',
                'REDIS_ADDRESS': f'redis://127.0.0.1:{redisport}', 'REDIS_PASSWORD': '',
            })
            for service in ['LISTING', 'TRADE']:
                env.update({
                    service + '_DB_URL': f'jdbc:postgresql://localhost:{pgport}/{service.lower()}_db',
                    service + '_DB_USERNAME': 'postgres', service + '_DB_PASSWORD': 'memory-test',
                })
            log = (out / f'{phase}-{module}-{repeat}.log').open('w')
            started = time.monotonic()
            process = subprocess.Popen([
                str(java / 'java'), '-Xmx160m', '-XX:+UseSerialGC', '-XX:MaxMetaspaceSize=96m',
                '-XX:MaxDirectMemorySize=32m', '-XX:ActiveProcessorCount=2', '-jar', str(jar),
                f'--server.port={port}', '--server.address=127.0.0.1',
                f'--marketplace.governance.redis-address=redis://127.0.0.1:{redisport}',
            ], env=env, stdout=log, stderr=subprocess.STDOUT)
            try:
                while True:
                    try:
                        with urllib.request.urlopen(f'http://127.0.0.1:{port}/actuator/health', timeout=1) as response:
                            if response.status == 200:
                                break
                    except OSError:
                        pass
                    if process.poll() is not None or time.monotonic() - started > 45:
                        raise RuntimeError(f'{phase} {module} startup failed; see log')
                    time.sleep(.1)
                startup = (time.monotonic() - started) * 1000
                time.sleep(3)
                command(str(java / 'jcmd'), str(process.pid), 'GC.run')
                raw = command(str(java / 'jcmd'), str(process.pid), 'GC.heap_info')
                (out / f'{phase}-{module}-{repeat}.txt').write_text(raw + '\n')
                heap = sum(map(int, re.findall(r'^ (?:def new generation|tenured generation).*?used (\d+)K', raw, re.M)))
                meta = int(re.search(r'Metaspace\s+used (\d+)K', raw)[1])
                assert heap > 0
                writer.writerow([phase, module, repeat, heap, meta, round(startup)])
                csvfile.flush()
            finally:
                process.terminate()
                process.wait(timeout=15)
                log.close()
