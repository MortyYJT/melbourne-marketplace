#!/usr/bin/env python3
"""Independently recompute query quantiles from committed CSVs and render report tables."""
import csv
import gzip
import json
import math
from pathlib import Path
from datetime import datetime
from statistics import mean
import sys

root = Path(sys.argv[1] if len(sys.argv) > 1 else 'docs/experiments/results/t4-search')
load = lambda p: json.loads(p.read_text())
instant = lambda value: datetime.fromisoformat(value.replace('Z', '+00:00')).timestamp()
resources = [json.loads(line) for line in (root / 'resources.jsonl').read_text().splitlines()]
rows = []
for path in sorted(root.glob('query-*.json')):
    data = load(path)
    backend, scale = data['backend'], data['rows']
    samples = {}
    errors = 0
    with gzip.open(path.with_suffix('.csv.gz'), 'rt') as stream:
        for row in csv.DictReader(stream):
            if row['success'] != 'true':
                errors += 1
                continue
            samples.setdefault(row['query'], []).append(int(row['latencyNanos']))
    for name, values in samples.items():
        values.sort()
        assert len(values) == data['queries'][name]['samples']
        for key, fraction in [('p50Millis', .5), ('p95Millis', .95), ('p99Millis', .99)]:
            expected = values[math.ceil(len(values) * fraction) - 1] / 1e6
            assert abs(expected - data['queries'][name][key]) < 1e-8, (path, key)
    assert errors == data['errors']
    assert sum(map(len, samples.values())) == data['overall']['samples']
    all_values = sorted(value for values in samples.values() for value in values)
    for key, fraction in [('p50Millis', .5), ('p95Millis', .95), ('p99Millis', .99)]:
        expected = all_values[math.ceil(len(all_values) * fraction) - 1] / 1e6
        assert abs(expected - data['overall'][key]) < 1e-8
    assert abs(len(all_values) / data['overall']['elapsedSeconds'] - data['overall']['throughputPerSecond']) < 1e-8
    phase = f'query-{backend}-{scale}'
    start, end = instant(data['startedAt']) + 1, instant(data['endedAt']) - 1
    observed = [r for r in resources if r['phase'] == phase and r['backend'] == backend and start <= instant(r['at']) <= end]
    driver = [r for r in resources if r['phase'] == phase and r['backend'] == 'driver' and start <= instant(r['at']) <= end]
    data['resourceSamples'] = len(observed)
    if observed:
        data['cpuMeanPercentOfOneCore'] = mean(float(r['docker']['CPUPerc'].rstrip('%')) for r in observed)
        data['peakRssMiB'] = max(r['rssKiB'] for r in observed) / 1024
        data['peakPssMiB'] = max(r['pssKiB'] for r in observed) / 1024
        data['oomKills'] = max(r.get('oomKills', 0) for r in observed)
    if len(driver) >= 2:
        driver.sort(key=lambda r: r['at'])
        data['driverCpuPercentOfOneCore'] = (driver[-1]['cpuNanos'] - driver[0]['cpuNanos']) / ((instant(driver[-1]['at']) - instant(driver[0]['at'])) * 1e9) * 100
        data['driverPeakRssMiB'] = max(r['rssKiB'] for r in driver) / 1024
    rows.append(data)
rows.sort(key=lambda d: (d['rows'], d['backend']))
(root / 'aggregate.json').write_text(json.dumps(rows, indent=2) + '\n')
lines = ['# Generated T4 tables', '', 'All quantiles were independently checked against raw request samples.', '',
         '| Rows | Backend | Samples | P95 ms | P99 ms | Achieved reads/s | Errors |', '|---:|---|---:|---:|---:|---:|---:|']
for d in rows:
    s = d['overall']
    lines.append(f"| {d['rows']:,} | {d['backend']} | {s['samples']:,} | {s['p95Millis']:.2f} | {s['p99Millis']:.2f} | {s['throughputPerSecond']:.1f} | {d['errors']} |")
lines += ['', '| Rows | Query in mixed load | PG P95/P99 ms | ES P95/P99 ms |', '|---:|---|---:|---:|']
for scale in sorted({d['rows'] for d in rows}):
    both = {d['backend']: d for d in rows if d['rows'] == scale}
    if set(both) != {'es', 'pg'}:
        continue
    for name in sorted(both['pg']['queries']):
        p, e = both['pg']['queries'][name], both['es']['queries'][name]
        lines.append(f"| {scale:,} | {name} | {p['p95Millis']:.2f} / {p['p99Millis']:.2f} | {e['p95Millis']:.2f} / {e['p99Millis']:.2f} |")
lines += ['', '| Rows | Backend | CPU mean % (one core=100%) | RSS sum peak MiB | PSS peak MiB | Samples |', '|---:|---|---:|---:|---:|---:|']
for d in rows:
    if d['resourceSamples']:
        lines.append(f"| {d['rows']:,} | {d['backend']} | {d['cpuMeanPercentOfOneCore']:.1f} | {d['peakRssMiB']:.1f} | {d['peakPssMiB']:.1f} | {d['resourceSamples']} |")
lines += ['', '| Rows | PG total MiB | PG indexes MiB | PG GIN MiB | ES store MiB |', '|---:|---:|---:|---:|---:|']
for path in sorted(root.glob('scale-*.json'), key=lambda p: int(p.stem.split('-')[1])):
    d = load(path)
    if d['status'] != 'complete':
        continue
    p, e = d['storage']['pg'], d['storage']['es']['store']
    lines.append(f"| {d['rows']:,} | {p['total_bytes']/2**20:.2f} | {p['index_bytes']/2**20:.2f} | {p['gin_bytes']/2**20:.2f} | {e['size_in_bytes']/2**20:.2f} |")
lines += ['', '| Rows | Visibility samples | P50 ms | P95 ms | P99 ms | Max ms |', '|---:|---:|---:|---:|---:|---:|']
for path in sorted(root.glob('visibility-*.json'), key=lambda p: int(p.stem.split('-')[1])):
    d = load(path)
    lines.append(f"| {int(path.stem.split('-')[1]):,} | {d['samples']} | {d['p50Millis']:.2f} | {d['p95Millis']:.2f} | {d['p99Millis']:.2f} | {d['maxMillis']:.2f} |")
lines += ['', '| Fault | Recovery/check window ms | Missing | Extra | Changed |', '|---|---:|---:|---:|---:|']
for path in sorted(root.glob('fault-*.json')):
    d = load(path)
    r = d['reconciliation']
    lines.append(f"| {path.stem[6:]} | {d.get('recoveryMillis', d.get('rebuildMillis')):.1f} | {r['missing']} | {r['extra']} | {r['changed']} |")
(root / 'tables.md').write_text('\n'.join(lines) + '\n')
print('Raw quantiles/counts verified; wrote aggregate.json and tables.md')
