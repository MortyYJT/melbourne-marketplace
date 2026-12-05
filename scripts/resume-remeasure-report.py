#!/usr/bin/env python3
"""Summarize the resume re-measurement runs into Markdown tables (median and min-max of repeats)."""
import csv
import json
import os
import re
import statistics
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RESULT = Path(os.environ.get('RESUME_REMEASURE_RESULT', ROOT / 'docs/experiments/results/resume-remeasure'))
BOUND_MS = 100.0
TIGHT_MS = 10.0


def med(values, digits=1):
    values = [v for v in values if v == v]  # drop NaN
    if not values:
        return 'n/a'
    m, lo, hi = statistics.median(values), min(values), max(values)
    return f'{m:,.{digits}f} ({lo:,.{digits}f}–{hi:,.{digits}f})'


def pct(new, old):
    return f'{(new - old) / old * 100:+.0f}%'


def cache():
    rows = list(csv.DictReader((RESULT / 'cache/measurements.csv').open()))
    for r in rows:
        for k in ('reads', 'db_reads', 'selects', 'pg_listing_selects', 'redis_commands', 'l1_hits',
                  'l2_hits', 'errors', 'expected', 'completed', 'load', 'repeat'):
            r[k] = int(r[k])
        for k in ('throughput_rps', 'p50_ms', 'p95_ms', 'p99_ms', 'p999_ms', 'max_ms'):
            r[k] = float(r[k])
    out = []
    closed = defaultdict(list)
    for r in rows:
        if r['mode'] == 'closed':
            closed[(r['group'], r['distribution'], r['load'])].append(r)
    groups = sorted({k[0] for k in closed})
    out.append('## Closed loop (no think time), median (min–max) of repeats\n')
    out.append('| Group | Dist | Clients | n | reads/s | P50 ms | P95 ms | P99 ms | SELECT/1k reads (app) | SELECT/1k (pg_stat_statements) | Redis cmds/1k reads | combined hit % | L1+shared % | errors |')
    out.append('|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|')
    for key in sorted(closed):
        g = closed[key]
        out.append('| ' + ' | '.join([
            key[0], key[1], str(key[2]), str(len(g)),
            med([r['throughput_rps'] for r in g], 0),
            med([r['p50_ms'] for r in g], 3),
            med([r['p95_ms'] for r in g], 3),
            med([r['p99_ms'] for r in g], 3),
            med([1000 * r['selects'] / r['reads'] for r in g], 2),
            med([1000 * r['pg_listing_selects'] / r['reads'] for r in g], 2),
            med([1000 * r['redis_commands'] / r['reads'] for r in g], 2),
            med([100 * (1 - r['db_reads'] / r['reads']) for r in g], 2),
            med([100 * r['l1_hits'] / r['reads'] for r in g], 2),
            str(sum(r['errors'] for r in g)),
        ]) + ' |')
    out.append('\n## Closed loop: change relative to A (medians, same distribution and clients)\n')
    out.append('| Group | Dist | Clients | reads/s vs A | P95 ms (A → group) | P95 change | P99 ms (A → group) | P99 change | SELECT/1k (A → group) | SELECT reduction |')
    out.append('|---|---|---:|---:|---:|---:|---:|---:|---:|---:|')
    for key in sorted(closed):
        if key[0] == 'A' or ('A',) + key[1:] not in closed:
            continue
        a, g = closed[('A',) + key[1:]], closed[key]
        m = lambda rs, f: statistics.median(f(r) for r in rs)
        tp = lambda r: r['throughput_rps']
        sel = lambda r: 1000 * r['selects'] / r['reads']
        out.append('| ' + ' | '.join([
            key[0], key[1], str(key[2]),
            f'{m(g, tp) / m(a, tp):,.2f}×',
            f"{m(a, lambda r: r['p95_ms']):.3f} → {m(g, lambda r: r['p95_ms']):.3f}",
            pct(m(g, lambda r: r['p95_ms']), m(a, lambda r: r['p95_ms'])),
            f"{m(a, lambda r: r['p99_ms']):.3f} → {m(g, lambda r: r['p99_ms']):.3f}",
            pct(m(g, lambda r: r['p99_ms']), m(a, lambda r: r['p99_ms'])),
            f'{m(a, sel):.1f} → {m(g, sel):.1f}',
            f'{(1 - m(g, sel) / m(a, sel)) * 100:.1f}%',
        ]) + ' |')

    # Open loop: the ladder stops at the first step that misses the bound.
    open_rows = [r for r in rows if r['mode'] == 'open']
    if open_rows:
        ladder = sorted({r['load'] for r in open_rows})
        steps = defaultdict(lambda: defaultdict(dict))
        for r in open_rows:
            steps[(r['group'], r['distribution'])][r['repeat']][r['load']] = r

        def ok(r, bound):
            return (r['completed'] + r['errors'] >= r['expected'] and r['errors'] == 0
                    and r['p99_ms'] <= bound)

        def max_rate(by_rate, bound):
            best = 0
            for rate in ladder:
                r = by_rate.get(rate)
                if r is None or not ok(r, bound):
                    break
                best = rate
            return best

        top = ladder[-1]
        out.append(f'\n## Open loop: highest ladder rate sustained (all requests done, 0 errors, P99 ≤ bound)\n')
        out.append(f'Ladder: {", ".join(f"{x:,}" for x in ladder)} reads/s. Latency from intended start. '
                   f'"≥{top:,}" means the top step passed (ladder ceiling, not a saturation point).\n')
        out.append(f'| Group | Dist | per-repeat max rate, P99 ≤ {BOUND_MS:g} ms | median | per-repeat max rate, P99 ≤ {TIGHT_MS:g} ms | median |')
        out.append('|---|---|---|---:|---|---:|')
        fmt = lambda v: f'≥{v:,}' if v == top else f'{v:,}'
        for key in sorted(steps):
            reps = steps[key]
            loose = [max_rate(reps[i], BOUND_MS) for i in sorted(reps)]
            tight = [max_rate(reps[i], TIGHT_MS) for i in sorted(reps)]
            out.append(f'| {key[0]} | {key[1]} | {", ".join(fmt(v) for v in loose)} | {fmt(int(statistics.median(loose)))} '
                       f'| {", ".join(fmt(v) for v in tight)} | {fmt(int(statistics.median(tight)))} |')
        out.append('\n## Open loop: latency at equal offered rate, median (min–max) of repeats\n')
        out.append('| Group | Dist | offered reads/s | n | P50 ms | P95 ms | P99 ms | SELECT/1k reads | combined hit % | all done |')
        out.append('|---|---|---:|---:|---:|---:|---:|---:|---:|---|')
        for key in sorted(steps):
            for rate in ladder:
                g = [reps[rate] for reps in steps[key].values() if rate in reps]
                if not g:
                    continue
                out.append('| ' + ' | '.join([
                    key[0], key[1], f'{rate:,}', str(len(g)),
                    med([r['p50_ms'] for r in g], 3), med([r['p95_ms'] for r in g], 3),
                    med([r['p99_ms'] for r in g], 3),
                    med([1000 * r['selects'] / max(r['reads'], 1) for r in g], 1),
                    med([100 * (1 - r['db_reads'] / max(r['reads'], 1)) for r in g], 2),
                    f"{sum(r['completed'] + r['errors'] >= r['expected'] for r in g)}/{len(g)}",
                ]) + ' |')
    load = [float(r['loadavg_1m']) for r in rows if r['loadavg_1m']]
    out.append(f'\nCells: {len(rows)}. Host 1-min load average at cell start (includes this harness): '
               f'median {statistics.median(load):.2f}, range {min(load):.2f}–{max(load):.2f}.')
    (RESULT / 'cache/tables.md').write_text('\n'.join(out) + '\n')
    print('\n'.join(out))


def search():
    root = RESULT / 'search'
    runs = defaultdict(list)
    for f in sorted(root.glob('query-*.json')):
        m = re.match(r'query-(pg-custom|pg|es)-(\d+)(?:-r(\d+))?\.json', f.name)
        if not m:
            continue
        runs[(int(m.group(2)), m.group(1))].append(json.loads(f.read_text()))
    out = ['## Mixed closed-loop query load, median (min–max) of repeats\n',
           '| Rows | Run | n | samples | P50 ms | P95 ms | P99 ms | reads/s | errors | generic/custom plans (geo, filters) |',
           '|---:|---|---:|---:|---:|---:|---:|---:|---:|---|']
    for key in sorted(runs):
        g = runs[key]
        o = [d['overall'] for d in g]
        plans = ''
        if key[1] != 'es':
            parts = []
            for d in g:
                q = d['preparedPlans']['byQuery']
                parts.append('/'.join(f"{q.get(n, {}).get('generic', 0)}g{q.get(n, {}).get('custom', 0)}c"
                                      for n in ('geo-distance', 'filters-newest')))
            plans = '; '.join(parts)
        out.append('| ' + ' | '.join([
            f'{key[0]:,}', key[1], str(len(g)), med([x['samples'] for x in o], 0),
            med([x['p50Millis'] for x in o], 2), med([x['p95Millis'] for x in o], 2),
            med([x['p99Millis'] for x in o], 2), med([x['throughputPerSecond'] for x in o], 1),
            str(sum(d['errors'] for d in g)), plans]) + ' |')
    out.append('\n## Per query P50 / P95 ms, median of repeats\n')
    out.append('| Rows | Run | text-newest | filters-newest | geo-distance |')
    out.append('|---:|---|---|---|---|')
    for key in sorted(runs):
        cells = []
        for name in ('text-newest', 'filters-newest', 'geo-distance'):
            q = [d['queries'][name] for d in runs[key]]
            cells.append(f"{statistics.median(x['p50Millis'] for x in q):.2f} / "
                         f"{statistics.median(x['p95Millis'] for x in q):.2f}")
        out.append(f'| {key[0]:,} | {key[1]} | ' + ' | '.join(cells) + ' |')
    out.append('\n## Ratios (medians)\n')
    for rows in sorted({k[0] for k in runs}):
        get = lambda run, f: statistics.median(d['overall'][f] for d in runs.get((rows, run), [])) if runs.get((rows, run)) else None
        for base, new in (('pg', 'pg-custom'), ('pg', 'es'), ('pg-custom', 'es')):
            b95, n95 = get(base, 'p95Millis'), get(new, 'p95Millis')
            if b95 is None or n95 is None:
                continue
            bt, nt = get(base, 'throughputPerSecond'), get(new, 'throughputPerSecond')
            b99, n99 = get(base, 'p99Millis'), get(new, 'p99Millis')
            out.append(f'- {rows:,} rows, {base} → {new}: P95 {b95:,.2f} → {n95:,.2f} ms ({b95 / n95:,.1f}× lower), '
                       f'P99 {b99:,.2f} → {n99:,.2f} ms ({b99 / n99:,.1f}× lower), '
                       f'reads/s {bt:,.1f} → {nt:,.1f} ({nt / bt:,.1f}×)')
    # PG block reads during each PG query phase, from cumulative docker BlockIO.
    res = root / 'resources.jsonl'
    if res.exists():
        unit = {'B': 1, 'kB': 1e3, 'MB': 1e6, 'GB': 1e9, 'TB': 1e12}
        phases = defaultdict(list)
        for line in res.read_text().splitlines():
            d = json.loads(line)
            if d.get('backend') in ('pg', 'es') and 'docker' in d and d['phase'].startswith('query-'):
                read = d['docker']['BlockIO'].split(' / ')[0]
                num, u = re.match(r'([\d.]+)\s*([a-zA-Z]+)', read).groups()
                phases[(d['phase'], d['backend'])].append((float(num) * unit[u], d['docker']['MemUsage']))
        out.append('\n## Container block reads during query phases (docker stats samples)\n')
        out.append('| Phase | Container | samples | block read growth MB | last MemUsage |')
        out.append('|---|---|---:|---:|---|')
        for (phase, backend), s in sorted(phases.items()):
            out.append(f'| {phase} | {backend} | {len(s)} | {(s[-1][0] - s[0][0]) / 1e6:,.1f} | {s[-1][1]} |')
    (root / 'tables.md').write_text('\n'.join(out) + '\n')
    print('\n'.join(out))


if __name__ == '__main__':
    for name in sys.argv[1:] or ['cache', 'search']:
        {'cache': cache, 'search': search}[name]()
