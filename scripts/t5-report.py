#!/usr/bin/env python3
"""Portable analysis of the opt-in T5 raw CSVs (stdlib only).

Classification per logical operation:
- correct: 2xx whose body passed the harness's semantic checks (valid=true);
- rejected: HTTP 429 from a limiter or hot-key rule (deliberate admission control);
- system_errors: transport failure (status 0) or any 5xx, including breaker/bulkhead 503;
- incorrect: anything else (unvalidated 2xx, unexpected 4xx).
Latency is measured from the scheduled arrival, not the dispatch, so a stalled
generator cannot hide queueing (coordinated omission).
"""
import csv
import gzip
import math
import statistics
import sys
from collections import defaultdict
from pathlib import Path

PHASES = ('pre', 'fault', 'recovery', 'control')


def percentile(values, p):
    if not values:
        return float('nan')
    ordered = sorted(values)
    return ordered[max(0, math.ceil(p / 100 * len(ordered)) - 1)]


def outcome(row):
    status = int(row['status'])
    if 200 <= status < 300 and str(row['valid']).lower() == 'true':
        return 'correct'
    if status == 429:
        return 'rejected'
    if status == 0 or status >= 500:
        return 'system_errors'
    return 'incorrect'


def request_class(row):
    """Targeted publishes are the injected storm, reported apart from normal publishes."""
    kind = row['kind']
    if str(row['targeted']).lower() == 'true' and not kind.startswith('hot-'):
        return 'storm-' + kind
    return kind


def summarize(rows, seconds):
    counts = dict(correct=0, rejected=0, system_errors=0, incorrect=0)
    latencies, nonhot, nonhot_ok = [], 0, 0
    for row in rows:
        kind = outcome(row)
        counts[kind] += 1
        latencies.append(float(row['end_ms']) - float(row['scheduled_ms']))
        if str(row['targeted']).lower() != 'true':
            nonhot += 1
            nonhot_ok += kind == 'correct'
    result = dict(counts, offered=len(rows), offered_rps=len(rows) / seconds,
                  effective_rps=counts['correct'] / seconds,
                  rejection_rate=counts['rejected'] / len(rows) if rows else float('nan'),
                  nonhot_success=nonhot_ok / nonhot if nonhot else float('nan'))
    for p in (50, 90, 95, 99):
        result[f'p{p}_ms'] = percentile(latencies, p)
    return result


def recovery_ms(rows, restored_ms, end_ms, baseline_success, bucket_ms=1000):
    """Time after restore until every later 1 s arrival bucket of non-hot work keeps
    at least 95% of the pre-fault success rate; 0 when no bucket ever falls below."""
    if math.isnan(restored_ms) or math.isnan(baseline_success):
        return float('nan')
    buckets = defaultdict(lambda: [0, 0])
    for row in rows:
        due = float(row['scheduled_ms'])
        if due >= restored_ms and str(row['targeted']).lower() != 'true':
            b = buckets[int((due - restored_ms) // bucket_ms)]
            b[0] += 1
            b[1] += outcome(row) == 'correct'
    last_bad = -1
    for index in range(int((end_ms - restored_ms) // bucket_ms) + 1):
        total, ok = buckets.get(index, (0, 0))
        if total and ok / total < 0.95 * baseline_success:
            last_bad = index
    return (last_bad + 1) * bucket_ms


def mean_sd(values):
    values = [v for v in values if not (isinstance(v, float) and math.isnan(v))]
    if not values:
        return 'n/a'
    if len(values) == 1:
        return f'{values[0]:.3g}'
    return f'{statistics.mean(values):.3g} ± {statistics.stdev(values):.2g}'


def exists(path):
    return Path(path).exists() or Path(str(path) + '.gz').exists()


def read(path):
    # Large raw files are committed gzipped, like the T3 results.
    path = Path(path)
    opener = (lambda: open(path, newline='')) if path.exists() else \
        (lambda: gzip.open(str(path) + '.gz', 'rt', newline=''))
    with opener() as handle:
        return list(csv.DictReader(handle))


def analyse(directory):
    directory = Path(directory)
    runs = {r['run']: r for r in read(directory / 'runs.csv')}
    by_run = defaultdict(list)
    for row in read(directory / 'requests.csv'):
        by_run[row['run']].append(row)
    metrics = defaultdict(list)
    if exists(directory / 'metrics.csv'):
        for row in read(directory / 'metrics.csv'):
            metrics[(row['run'], row['app'])].append(row)

    lines, overall = [], []
    for name, run in runs.items():
        rows = by_run[name]
        seconds = float(run['seconds'])
        started, restored = float(run['fault_started_ms']), float(run['fault_restored_ms'])
        windows = {'all': (rows, float(run['wall_ms']) / 1000)}
        if not math.isnan(started):
            windows['pre'] = ([r for r in rows if r['phase'] == 'pre'], started / 1000)
            windows['fault'] = ([r for r in rows if r['phase'] == 'fault'], (restored - started) / 1000)
            windows['recovery'] = ([r for r in rows if r['phase'] == 'recovery'], seconds - restored / 1000)
        pre_success = summarize(windows['pre'][0], 1)['nonhot_success'] if 'pre' in windows else float('nan')
        recovery = recovery_ms(rows, restored, seconds * 1000, pre_success)
        for window, (subset, length) in windows.items():
            classes = defaultdict(list)
            for row in subset:
                classes[request_class(row)].append(row)
            classes['ALL'] = subset
            for kind, members in classes.items():
                if not members:
                    continue
                s = summarize(members, length)
                lines.append(dict(run=name, repeat=run['repeat'], governance=run['governance'],
                                  fault=run['fault'], window=window, kind=kind, **s))
        totals = summarize(rows, float(run['wall_ms']) / 1000)
        app_stats = {}
        for (metric_run, app), samples in metrics.items():
            if metric_run != name or not samples:
                continue
            def column(key):
                # Tomcat reports -1 busy threads when requests run on virtual threads.
                return [float(s[key]) for s in samples if s[key] not in ('', 'NaN', 'nan') and float(s[key]) >= 0]
            def delta(key):
                # Restarted processes reset counters; sum positive deltas per pid.
                total, last = 0.0, {}
                for s in samples:
                    if s[key] in ('', 'NaN', 'nan'):
                        continue
                    value, pid = float(s[key]), s['pid']
                    if pid in last:
                        total += max(0.0, value - last[pid])
                    last[pid] = value
                return total
            app_stats[app] = dict(cpu_s=delta('cpu_seconds'), gc_count=delta('gc_count'),
                                  gc_s=delta('gc_seconds'),
                                  heap_max_mb=max(column('heap_bytes'), default=float('nan')) / 2 ** 20,
                                  threads_max=max(column('platform_threads'), default=float('nan')),
                                  hikari_active_max=max(column('hikari_active'), default=float('nan')),
                                  hikari_pending_max=max(column('hikari_pending'), default=float('nan')),
                                  hikari_timeouts=delta('hikari_timeouts'),
                                  tomcat_busy_max=max(column('tomcat_busy'), default=float('nan')) if 'tomcat_busy' in samples[0] else float('nan'),
                                  metaspace_max_mb=max(column('metaspace_bytes'), default=float('nan')) / 2 ** 20 if 'metaspace_bytes' in samples[0] else float('nan'))
        overall.append(dict(run=name, repeat=run['repeat'], governance=run['governance'], fault=run['fault'],
                            recovery_ms=recovery, authority_peak=run['authority_peak'], apps=app_stats, **totals))
    return lines, overall


def write(directory, lines, overall):
    directory = Path(directory)
    keys = ['run', 'repeat', 'governance', 'fault', 'window', 'kind', 'offered', 'correct', 'rejected',
            'system_errors', 'incorrect', 'offered_rps', 'effective_rps', 'rejection_rate', 'nonhot_success',
            'p50_ms', 'p90_ms', 'p95_ms', 'p99_ms']
    with open(directory / 'summary-by-class.csv', 'w', newline='') as handle:
        writer = csv.DictWriter(handle, keys, extrasaction='ignore')
        writer.writeheader()
        writer.writerows(lines)
    app_keys = ['cpu_s', 'gc_count', 'gc_s', 'heap_max_mb', 'threads_max', 'hikari_active_max',
                'hikari_pending_max', 'hikari_timeouts', 'tomcat_busy_max', 'metaspace_max_mb']
    with open(directory / 'summary-processes.csv', 'w', newline='') as handle:
        writer = csv.writer(handle)
        writer.writerow(['run', 'governance', 'fault', 'app'] + app_keys)
        for run in overall:
            for app, stats in sorted(run['apps'].items()):
                writer.writerow([run['run'], run['governance'], run['fault'], app]
                                + [f'{stats[k]:.3f}' for k in app_keys])

    # Mean ± sample stdev across repetitions, grouped by (fault, governance).
    groups = defaultdict(list)
    for run in overall:
        groups[(run['fault'], run['governance'])].append(run)
    class_groups = defaultdict(list)
    for line in lines:
        class_groups[(line['fault'], line['governance'], line['window'], line['kind'])].append(line)
    out = ['# T5 summary (generated by scripts/t5-report.py)', '',
           'Mean ± sample stdev across repetitions. Latency from scheduled arrival. '
           '`rej` = HTTP 429 share; `sys` = transport/5xx count; `nonhot` = correct share of non-targeted work.', '',
           '## Whole measured window per run', '',
           '| fault | gov | n | offered | correct/s | nonhot | rej | sys | incorrect | P99 ms | recovery ms |',
           '|---|---|---|---|---|---|---|---|---|---|---|']
    for (fault, governance), members in sorted(groups.items()):
        out.append('| {} | {} | {} | {} | {} | {} | {} | {} | {} | {} | {} |'.format(
            fault, governance, len(members), mean_sd([m['offered'] for m in members]),
            mean_sd([m['effective_rps'] for m in members]), mean_sd([m['nonhot_success'] for m in members]),
            mean_sd([m['rejection_rate'] for m in members]), mean_sd([m['system_errors'] for m in members]),
            mean_sd([m['incorrect'] for m in members]), mean_sd([m['p99_ms'] for m in members]),
            mean_sd([m['recovery_ms'] for m in members])))
    out += ['', '## Per class and phase', '',
            '| fault | gov | window | class | offered | correct/s | nonhot | 429 | sys | P50 | P90 | P95 | P99 |',
            '|---|---|---|---|---|---|---|---|---|---|---|---|---|']
    phased = {(f, g) for (f, g, w, _) in class_groups if w != 'all'}
    for (fault, governance, window, kind), members in sorted(class_groups.items()):
        if window == 'all' and (fault, governance) in phased:
            continue
        out.append('| {} | {} | {} | {} | {} | {} | {} | {} | {} | {} | {} | {} | {} |'.format(
            fault, governance, window, kind, mean_sd([m['offered'] for m in members]),
            mean_sd([m['effective_rps'] for m in members]), mean_sd([m['nonhot_success'] for m in members]),
            mean_sd([m['rejected'] for m in members]), mean_sd([m['system_errors'] for m in members]),
            *(mean_sd([m[f'p{p}_ms'] for m in members]) for p in (50, 90, 95, 99))))
    out += ['', '## Process metrics (per run, summed over the measured window)', '',
            '| fault | gov | app | CPU s | GC n | GC s | heap max MiB | threads max | Hikari active max | pending max | timeouts | Tomcat busy max | Metaspace max MiB |',
            '|---|---|---|---|---|---|---|---|---|---|---|---|---|']
    app_groups = defaultdict(list)
    for run in overall:
        for app, stats in run['apps'].items():
            app_groups[(run['fault'], run['governance'], app)].append(stats)
    for (fault, governance, app), members in sorted(app_groups.items()):
        out.append('| {} | {} | {} | {} |'.format(fault, governance, app, ' | '.join(
            mean_sd([m[k] for m in members]) for k in app_keys)))
    (directory / 'summary.md').write_text('\n'.join(out) + '\n')


def max_in_window(times_ms, window_ms=1000):
    """Largest number of events inside any half-open window of the given length."""
    ordered, best, low = sorted(times_ms), 0, 0
    for high, value in enumerate(ordered):
        while ordered[low] <= value - window_ms:
            low += 1
        best = max(best, high - low + 1)
    return best


def algorithms(directory):
    directory = Path(directory)
    groups = defaultdict(list)
    for row in read(directory / 'algorithms.csv'):
        groups[(row['pattern'], row['algorithm'], row['repeat'])].append(row)
    memory = {(r['pattern'], r['algorithm'], r['repeat']): r['key_bytes'] for r in read(directory / 'algorithms-memory.csv')}
    per_run = defaultdict(list)
    for (pattern, algorithm, repeat), rows in groups.items():
        admitted = [float(r['sent_ms']) for r in rows if r['admitted'] == 'true']
        latency = [float(r['latency_us']) for r in rows]
        lateness = [float(r['sent_ms']) - float(r['scheduled_ms']) for r in rows]
        bytes_ = memory.get((pattern, algorithm, repeat), '')
        per_run[(pattern, algorithm)].append(dict(
            offered=len(rows), admitted=len(admitted), max_1s=max_in_window(admitted) if admitted else 0,
            p50_us=percentile(latency, 50), p99_us=percentile(latency, 99), max_late_ms=max(lateness),
            key_bytes=float(bytes_) if bytes_ else float('nan')))
    out = ['# T5 rate-limit algorithms (generated by scripts/t5-report.py)', '',
           'Limit 50 per 1 s (token bucket 50/s, capacity 50). Mean ± sample stdev over repeats. '
           '`max in 1 s` = most admissions in any sliding 1 s interval (by send time). '
           '`late` = worst client dispatch lateness against the open-loop schedule.', '',
           '| pattern | algorithm | n | offered | admitted | max in 1 s | EVALSHA P50 µs | P99 µs | key bytes | late ms |',
           '|---|---|---|---|---|---|---|---|---|---|']
    for (pattern, algorithm), members in per_run.items():
        out.append('| {} | {} | {} | {} | {} | {} | {} | {} | {} | {} |'.format(
            pattern, algorithm, len(members), *(mean_sd([m[k] for m in members]) for k in
            ('offered', 'admitted', 'max_1s', 'p50_us', 'p99_us', 'key_bytes', 'max_late_ms'))))
    (directory / 'summary.md').write_text('\n'.join(out) + '\n')


def pool_timeline(directory):
    """Per-second view of each pool-fault run: detail reads served fast (<200 ms, i.e. without
    waiting for the DB) and Listing thread/pool pressure, for the case study."""
    directory = Path(directory)
    requests = defaultdict(list)
    for row in read(directory / 'requests.csv'):
        if row['fault'] == 'pool':
            requests[row['run']].append(row)
    samples = defaultdict(list)
    for row in read(directory / 'metrics.csv'):
        if row['run'] in requests and row['app'].startswith('listing'):
            samples[row['run']].append(row)
    with open(directory / 'pool-timeline.csv', 'w', newline='') as handle:
        writer = csv.writer(handle)
        writer.writerow(['run', 'second', 'detail', 'detail_correct', 'detail_fast', 'browse', 'browse_correct',
                         'tomcat_busy_max', 'hikari_pending_max', 'scrapes_missing'])
        for run, rows in sorted(requests.items()):
            start = min(int(s['epoch_ms']) for s in samples[run]) if samples[run] else 0
            for second in range(int(max(float(r['scheduled_ms']) for r in rows) // 1000) + 1):
                bucket = [r for r in rows if int(float(r['scheduled_ms']) // 1000) == second]
                detail = [r for r in bucket if r['kind'] == 'detail']
                browse = [r for r in bucket if r['kind'] == 'browse']
                metric = [m for m in samples[run] if (int(m['epoch_ms']) - start) // 1000 == second]
                values = lambda key: [float(m[key]) for m in metric if m[key] not in ('', 'NaN')]
                writer.writerow([run, second, len(detail), sum(outcome(r) == 'correct' for r in detail),
                                 sum(outcome(r) == 'correct' and float(r['end_ms']) - float(r['scheduled_ms']) < 200
                                     for r in detail),
                                 len(browse), sum(outcome(r) == 'correct' for r in browse),
                                 max(values('tomcat_busy'), default=''), max(values('hikari_pending'), default=''),
                                 sum(m['tomcat_busy'] in ('', 'NaN') for m in metric)])


def main(directory):
    if exists(Path(directory) / 'requests.csv') and any(
            r['fault'] == 'pool' for r in read(Path(directory) / 'runs.csv')):
        pool_timeline(directory)
    if exists(Path(directory) / 'algorithms.csv'):
        algorithms(directory)
        return
    lines, overall = analyse(directory)
    write(directory, lines, overall)


if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else 'docs/experiments/results/t5-governance')
