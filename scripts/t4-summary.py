#!/usr/bin/env python3
"""Independently recompute query quantiles from committed CSVs and render report tables."""
import csv
import gzip
import json
import math
from pathlib import Path
from datetime import datetime
import sys

root = Path(sys.argv[1] if len(sys.argv) > 1 else 'docs/experiments/results/t4-search')
load = lambda p: json.loads(p.read_text())
instant = lambda value: datetime.fromisoformat(value.replace('Z', '+00:00')).timestamp()
resources = [json.loads(line) for line in (root / 'resources.jsonl').read_text().splitlines()]
QUANTILES = [('p50Millis', .5), ('p90Millis', .9), ('p95Millis', .95), ('p99Millis', .99)]
rows = []
for path in sorted(root.glob('query-*.json')):
    data = load(path)
    backend, run, scale = data['backend'], data['run'], data['rows']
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
        for key, fraction in QUANTILES:
            expected = values[math.ceil(len(values) * fraction) - 1] / 1e6
            assert abs(expected - data['queries'][name][key]) < 1e-8, (path, key)
    assert errors == data['errors']
    assert sum(map(len, samples.values())) == data['overall']['samples']
    all_values = sorted(value for values in samples.values() for value in values)
    for key, fraction in QUANTILES:
        expected = all_values[math.ceil(len(all_values) * fraction) - 1] / 1e6
        assert abs(expected - data['overall'][key]) < 1e-8
    assert abs(len(all_values) / data['overall']['elapsedSeconds'] - data['overall']['throughputPerSecond']) < 1e-8
    # Integrated cgroup CPU accounting between the run's boundaries, per container.
    data['cgroup'] = {}
    for name, before in data['cpuStat']['before'].items():
        after = data['cpuStat']['after'][name]
        wall = after['wall_nanos'] - before['wall_nanos']
        data['cgroup'][name] = {
            'cpuPercentOfOneCore': (after['usage_usec'] - before['usage_usec']) * 1e3 / wall * 100,
            'throttledPeriods': after['nr_throttled'] - before['nr_throttled'],
            'throttledMillis': (after['throttled_usec'] - before['throttled_usec']) / 1e3}
    data['shareAtLeast40Millis'] = sum(v >= 40e6 for v in all_values) / len(all_values)
    phase = f'query-{run}-{scale}'
    start, end = instant(data['startedAt']) + 1, instant(data['endedAt']) - 1
    observed = [r for r in resources if r['phase'] == phase and r['backend'] == backend and start <= instant(r['at']) <= end]
    driver = [r for r in resources if r['phase'] == phase and r['backend'] == 'driver' and start <= instant(r['at']) <= end]
    data['resourceSamples'] = len(observed)
    if observed:
        data['peakRssMiB'] = max(r['rssKiB'] for r in observed) / 1024
        data['peakPssMiB'] = max(r['pssKiB'] for r in observed) / 1024
        data['oomKills'] = max(r.get('oomKills', 0) for r in observed)
    if len(driver) >= 2:
        driver.sort(key=lambda r: r['at'])
        data['driverCpuPercentOfOneCore'] = (driver[-1]['cpuNanos'] - driver[0]['cpuNanos']) / ((instant(driver[-1]['at']) - instant(driver[0]['at'])) * 1e9) * 100
        data['driverPeakRssMiB'] = max(r['rssKiB'] for r in driver) / 1024
    rows.append(data)
rows.sort(key=lambda d: (d['rows'], d['run']))
(root / 'aggregate.json').write_text(json.dumps(rows, indent=2) + '\n')
lines = ['# Generated T4 tables', '', 'All quantiles were independently checked against raw request samples.',
         'pg-serial is the PG run with max_parallel_workers_per_gather=0 for the baseline role.', '',
         '| Rows | Run | Samples | P50 ms | P90 ms | P95 ms | P99 ms | Share >= 40 ms | Achieved reads/s | Errors |',
         '|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|']
for d in rows:
    s = d['overall']
    lines.append(f"| {d['rows']:,} | {d['run']} | {s['samples']:,} | {s['p50Millis']:.2f} | {s['p90Millis']:.2f} | {s['p95Millis']:.2f} | {s['p99Millis']:.2f} | {d['shareAtLeast40Millis']:.1%} | {s['throughputPerSecond']:.1f} | {d['errors']} |")
lines += ['', '| Rows | Run | Query in mixed load | P50 ms | P90 ms | P95 ms | P99 ms |', '|---:|---|---|---:|---:|---:|---:|']
for d in rows:
    for name, q in sorted(d['queries'].items()):
        lines.append(f"| {d['rows']:,} | {d['run']} | {name} | {q['p50Millis']:.2f} | {q['p90Millis']:.2f} | {q['p95Millis']:.2f} | {q['p99Millis']:.2f} |")
lines += ['', '| Rows | Run | Container | Integrated CPU % (one core=100%) | Throttled periods | Throttled ms |', '|---:|---|---|---:|---:|---:|']
for d in rows:
    for name, c in sorted(d['cgroup'].items()):
        lines.append(f"| {d['rows']:,} | {d['run']} | {name} | {c['cpuPercentOfOneCore']:.1f} | {c['throttledPeriods']} | {c['throttledMillis']:.1f} |")
lines += ['', '| Rows | Run | Query | Custom plans | Generic plans | max_parallel_workers_per_gather |', '|---:|---|---|---:|---:|---|']
for d in rows:
    if 'preparedPlans' in d:
        workers = ','.join(d['preparedPlans']['maxParallelWorkersPerGather'])
        for name, c in d['preparedPlans']['byQuery'].items():
            lines.append(f"| {d['rows']:,} | {d['run']} | {name} | {c['custom']} | {c['generic']} | {workers} |")
lines += ['', '| Rows | Backend | Query (single client) | Samples | P50 ms | P95 ms | Max ms |', '|---:|---|---|---:|---:|---:|---:|']
for path in sorted(root.glob('solo-*.json'), key=lambda p: int(p.stem.split('-')[1])):
    scale, data = int(path.stem.split('-')[1]), load(path)
    raw = {}
    with path.with_suffix('.csv').open() as stream:
        for r in csv.DictReader(stream):
            raw.setdefault((r['backend'], r['query']), []).append(int(r['latencyNanos']))
    for backend, cases in data.items():
        for name, q in cases.items():
            values = sorted(raw[(backend, name)])
            assert len(values) == q['samples']
            for key, fraction in QUANTILES:
                assert abs(values[math.ceil(len(values) * fraction) - 1] / 1e6 - q[key]) < 1e-8
            lines.append(f"| {scale:,} | {backend} | {name} | {q['samples']} | {q['p50Millis']:.2f} | {q['p95Millis']:.2f} | {q['maxMillis']:.2f} |")
def walk(node):
    yield node
    for child in node.get('Plans', []):
        yield from walk(child)
lines += ['', '| Rows | Query | Plan | Execution ms | Planning ms | Workers launched | Scan nodes |', '|---:|---|---|---:|---:|---:|---|']
for path in sorted(root.glob('pg-plan-*.json'), key=lambda p: int(p.stem.split('-')[2])):
    scale = int(path.stem.split('-')[2])
    for name, entry in load(path).items():
        for variant, plan in entry['plans'].items():
            top = plan[0]
            nodes = list(walk(top['Plan']))
            launched = sum(n.get('Workers Launched', 0) for n in nodes)
            scans = sorted({n['Node Type'] + (f" {n['Index Name']}" if 'Index Name' in n else '') for n in nodes if 'Scan' in n['Node Type']})
            lines.append(f"| {scale:,} | {name} | {variant} | {top['Execution Time']:.2f} | {top['Planning Time']:.2f} | {launched} | {'; '.join(scans)} |")
lines += ['', '| Rows | Run | RSS sum peak MiB | PSS peak MiB | Samples |', '|---:|---|---:|---:|---:|']
for d in rows:
    if d['resourceSamples']:
        lines.append(f"| {d['rows']:,} | {d['run']} | {d['peakRssMiB']:.1f} | {d['peakPssMiB']:.1f} | {d['resourceSamples']} |")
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
rebuild = root / 'fault-rebuild.json'
if rebuild.exists():
    d = load(rebuild)
    lines += ['', '| Rebuild committed writes | After snapshot LSN | Writer s | Writes/s | SHARE lock ms |', '|---:|---:|---:|---:|---:|',
              f"| {d['committedWrites']} | {d['writesAfterSnapshotLsn']} | {d['writerSeconds']:.1f} | {d['writesPerSecond']:.1f} | {d['shareLockMillis']} |"]
(root / 'tables.md').write_text('\n'.join(lines) + '\n')
print('Raw quantiles/counts verified; wrote aggregate.json and tables.md')
