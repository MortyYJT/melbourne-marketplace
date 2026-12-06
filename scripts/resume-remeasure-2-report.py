#!/usr/bin/env python3
"""Summarize resume re-measurement round 2 (HTTP cache, governance storm, PG geo index).

Writes tables.md next to each experiment's raw files. Values are median (min-max) over repeats.
"""
import csv
import gzip
import json
import math
import os
import re
import statistics
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RESULT = Path(os.environ.get('RESUME_REMEASURE_RESULT', ROOT / 'docs/experiments/results/resume-remeasure-2'))


def med(values, digits=1):
    values = [v for v in values if v is not None and v == v]
    if not values:
        return 'n/a'
    m, lo, hi = statistics.median(values), min(values), max(values)
    return f'{m:,.{digits}f} ({lo:,.{digits}f}–{hi:,.{digits}f})'


def num(value):
    try:
        return float(value)
    except (TypeError, ValueError):
        return float('nan')


def cache_http():
    root = RESULT / os.environ.get('CACHE_DIR', 'cache-http')
    rows = list(csv.DictReader((root / 'measurements.csv').open()))
    out = ['## Highest open-loop rate sustained (all reads done, 0 errors, P99 ≤ 100 ms)\n',
           '| Group | per repeat (reads/s) | median | first failing step per repeat: P99 ms / reads done |',
           '|---|---|---:|---|']
    by_group = defaultdict(lambda: defaultdict(list))
    for r in rows:
        by_group[r['group']][int(r['repeat'])].append(r)
    limits = {}
    for group in sorted(by_group):
        best, fails = [], []
        for rep in sorted(by_group[group]):
            steps = sorted(by_group[group][rep], key=lambda r: int(r['rate']))
            ok = [int(r['rate']) for r in steps if r['sustained'] == 'true']
            best.append(max(ok) if ok else 0)
            bad = [r for r in steps if r['sustained'] != 'true']
            fails.append(f"{bad[0]['rate']}: {num(bad[0]['p99_ms']):,.0f} ms / {bad[0]['reads_ok']} of {bad[0]['expected_reads']}"
                         if bad else 'none (ladder top passed)')
        limits[group] = statistics.median(best)
        out.append(f"| {group} | {', '.join(f'{b:,}' for b in best)} | {statistics.median(best):,.0f} | {'; '.join(fails)} |")

    out.append('\n## Every step, median (min–max) over repeats\n')
    out.append('| Group | offered/s | n | P50 ms | P95 ms | P99 ms | SELECT/1k reads | hit % (1 − SELECT/read) | Redis cmds/read | Redis evictions | service CPU cores | max dispatch lag ms | sustained |')
    out.append('|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|')
    steps = defaultdict(list)
    for r in rows:
        steps[(r['group'], int(r['rate']))].append(r)
    for (group, rate), g in sorted(steps.items()):
        reads = lambda r: max(int(r['reads_ok']), 1)
        out.append('| ' + ' | '.join([
            group, f'{rate:,}', str(len(g)),
            med([num(r['p50_ms']) for r in g], 2), med([num(r['p95_ms']) for r in g], 2), med([num(r['p99_ms']) for r in g], 2),
            med([1000 * int(r['selects']) / reads(r) for r in g], 0),
            med([100 * (1 - int(r['selects']) / reads(r)) for r in g], 1),
            med([int(r['redis_commands']) / reads(r) for r in g], 2),
            med([int(r['redis_evicted']) for r in g], 0),
            med([num(r['listing_cpu_cores']) for r in g], 2),
            med([num(r['max_dispatch_lag_ms']) for r in g], 1),
            f"{sum(r['sustained'] == 'true' for r in g)}/{len(g)}"]) + ' |')
    load = [num(r['loadavg_1m']) for r in rows]
    out.append(f'\nSteps: {len(rows)}. Host 1-min load at step start: median {statistics.median(load):.2f}, '
               f'range {min(load):.2f}–{max(load):.2f}.')
    (root / 'tables.md').write_text('\n'.join(out) + '\n')
    print('\n'.join(out))


def percentile(values, p):
    if not values:
        return float('nan')
    ordered = sorted(values)
    return ordered[max(0, math.ceil(p / 100 * len(ordered)) - 1)]


def governance():
    root = RESULT / 'governance'
    path = root / 'requests.csv.gz'
    stream = gzip.open(path, 'rt') if path.exists() else (root / 'requests.csv').open()
    groups = defaultdict(list)
    for r in csv.DictReader(stream):
        if r['phase'] != 'fault':
            continue
        if r['kind'] == 'publish':
            cls = 'storm publish' if r['targeted'] == 'true' else 'normal publish'
        elif r['kind'] in ('browse', 'detail'):
            cls = 'browse+detail'
        else:
            cls = 'offer+trade'
        groups[(r['fault'], r['governance'], r['repeat'], cls)].append(r)
    cells = defaultdict(list)
    for (fault, gov, rep, cls), ops in groups.items():
        status = [int(o['status']) for o in ops]
        latency = [float(o['end_ms']) - float(o['scheduled_ms']) for o in ops]
        cells[(fault, cls, gov)].append({
            'n': len(ops),
            'success': 100 * sum(o['valid'] == 'true' for o in ops) / len(ops),
            'rejected': 100 * sum(s == 429 for s in status) / len(ops),
            'errors': 100 * sum(s == 0 or s >= 500 for s in status) / len(ops),
            'p50': percentile(latency, 50), 'p99': percentile(latency, 99)})
    out = ['## During the 8 s fault window, per request class (median (min–max) over repeats)\n',
           '| Fault | Class | Governance | ops/run | success % | 429 % | 5xx/transport % | P50 ms | P99 ms |',
           '|---|---|---|---:|---:|---:|---:|---:|---:|']
    for (fault, cls, gov), runs in sorted(cells.items()):
        out.append('| ' + ' | '.join([fault, cls, 'on' if gov == 'true' else 'off', med([x['n'] for x in runs], 0),
                                      med([x['success'] for x in runs], 1), med([x['rejected'] for x in runs], 1),
                                      med([x['errors'] for x in runs], 1), med([x['p50'] for x in runs], 0),
                                      med([x['p99'] for x in runs], 0)]) + ' |')
    metrics = defaultdict(lambda: defaultdict(list))
    for r in csv.DictReader((root / 'metrics.csv').open()):
        if r['app'].startswith('listing'):
            metrics[r['run']]['busy'].append(num(r['tomcat_busy']))
            metrics[r['run']]['pending'].append(num(r['hikari_pending']))
            metrics[r['run']]['threads'].append(num(r['platform_threads']))
    agg = defaultdict(lambda: defaultdict(list))
    for run, m in metrics.items():
        match = re.match(r'matrix-(\d+)-(true|false)-(.*)', run)
        if not match:
            continue
        key = (match.group(3), match.group(2))
        for name, values in m.items():
            agg[key][name].append(max(values))
    out.append('\n## Listing saturation (max over 1 s samples of either instance; median (min–max) over repeats)\n')
    out.append('| Fault | Governance | Tomcat busy max (of 50) | Hikari pending max | live platform threads max |')
    out.append('|---|---|---:|---:|---:|')
    for (fault, gov), m in sorted(agg.items()):
        out.append(f"| {fault} | {'on' if gov == 'true' else 'off'} | {med(m['busy'], 0)} | {med(m['pending'], 0)} | {med(m['threads'], 0)} |")
    (root / 'tables.md').write_text('\n'.join(out) + '\n')
    print('\n'.join(out))


def search_geo():
    root = RESULT / 'search-geo'
    runs = defaultdict(list)
    for f in sorted(root.glob('query-*.json')):
        m = re.match(r'query-(pg-geo-custom|pg-geo|pg-custom|pg|es)-(\d+)(?:-r(\d+))?\.json', f.name)
        if m:
            runs[(int(m.group(2)), m.group(1))].append(json.loads(f.read_text()))
    out = ['## Mixed closed-loop load (8 clients), median (min–max) of repeats\n',
           '| Rows | Run | n | P50 ms | P95 ms | P99 ms | reads/s | errors |', '|---:|---|---:|---:|---:|---:|---:|---:|']
    for key in sorted(runs):
        o = [d['overall'] for d in runs[key]]
        out.append(f"| {key[0]:,} | {key[1]} | {len(o)} | {med([x['p50Millis'] for x in o], 2)} | {med([x['p95Millis'] for x in o], 2)} | "
                   f"{med([x['p99Millis'] for x in o], 2)} | {med([x['throughputPerSecond'] for x in o], 1)} | {sum(d['errors'] for d in runs[key])} |")
    out.append('\n## Per query type (within the mixed run), median of repeats: P50 / P95 / P99 ms, reads/s\n')
    out.append('| Rows | Run | text-newest | filters-newest | geo-distance |')
    out.append('|---:|---|---|---|---|')
    for key in sorted(runs):
        cells = []
        for name in ('text-newest', 'filters-newest', 'geo-distance'):
            q = [d['queries'][name] for d in runs[key]]
            cells.append(' / '.join(f"{statistics.median(x[f]for x in q):,.2f}" for f in ('p50Millis', 'p95Millis', 'p99Millis'))
                         + f", {statistics.median(x['throughputPerSecond'] for x in q):,.1f}/s")
        out.append(f'| {key[0]:,} | {key[1]} | ' + ' | '.join(cells) + ' |')
    (root / 'tables.md').write_text('\n'.join(out) + '\n')
    print('\n'.join(out))


if __name__ == '__main__':
    for name in sys.argv[1:] or ['cache-http', 'governance', 'search-geo']:
        {'cache-http': cache_http, 'governance': governance, 'search-geo': search_geo}[name]()
