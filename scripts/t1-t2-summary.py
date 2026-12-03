#!/usr/bin/env python3
"""Recompute T1/T2 round-2 quantiles from the committed raw files, then render tables.md.

Usage: python3 scripts/t1-t2-summary.py [t1-results-dir] [t2-results-dir]
Fails (AssertionError) if a harness-reported quantile disagrees with the raw samples.
"""
import csv
import gzip
import json
import math
import sys
from pathlib import Path

QUANTILES = [('p50Millis', .50), ('p90Millis', .90), ('p95Millis', .95), ('p99Millis', .99)]


def nearest_rank(sorted_values, fraction):
    return sorted_values[max(0, math.ceil(len(sorted_values) * fraction) - 1)]


def check(summary, nanos, label):
    values = sorted(nanos)
    assert summary['samples'] == len(values), (label, summary['samples'], len(values))
    for key, fraction in QUANTILES:
        if values:
            expected = nearest_rank(values, fraction) / 1e6
            assert abs(expected - summary[key]) < 1e-6, (label, key, expected, summary[key])


def fmt(value, digits=2):
    return '—' if value is None else f'{value:,.{digits}f}'


def t1(root):
    lines = ['## T1', '', 'Acceptance latency is measured from each request\'s scheduled (open-loop) send time.']
    for rate_dir in sorted(root.glob('rate-*'), key=lambda p: float(p.name[5:])):
        lines += t1_rate(rate_dir)
    return lines


def t1_rate(root):
    lines = ['', f'### Arrival rate {root.name[5:]}/s', '',
             '| Rep | Batch | Requests | Effective/s | Completed/s | Rejection rate | P50 ms | P95 ms | P99 ms |'
             ' Final commit P95 ms | Peak lock waiters | PG CPU % | Errors |',
             '|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|']
    for path in sorted(root.glob('rep*.json')):
        rep = json.loads(path.read_text())
        for batch in rep['batches']:
            raw = root / f"requests-{rep['repetition']}-{batch['batch']}.csv.gz"
            with gzip.open(raw, 'rt') as stream:
                rows = list(csv.DictReader(stream))
            assert len(rows) == batch['requests'], raw
            check(batch['acceptanceLatency'], [int(r['doneNanos']) - int(r['intendedNanos']) for r in rows], raw)
            a, f = batch['acceptanceLatency'], batch['finalCommitLatency']
            lines.append(f"| {rep['repetition']} | {batch['batch']} | {batch['requests']:,} | {fmt(batch['effectivePerSecond'], 1)}"
                         f" | {fmt(batch['completedPerSecond'], 1)} | {batch['rejectionRate']:.1%} | {fmt(a['p50Millis'])}"
                         f" | {fmt(a['p95Millis'])} | {fmt(a['p99Millis'])} | {fmt(f.get('p95Millis'))}"
                         f" | {batch['lockWaits']['peakLockWaiters']} | {fmt(batch['pgCpuPercentOfOneCore'], 1)}"
                         f" | {batch['errorsOrTimeouts']} |")
    return lines


def t2(root):
    lines = ['## T2 round 2', '',
             '| Phase | Rep | Trades | Outbox events | Projection events | Repair→drained s | Peak unsent | Peak unprocessed |'
             ' Outbox retries | Duplicate deliveries | Duplicate effects | Publish/s | E2E P50 ms | E2E P95 ms | E2E P99 ms |',
             '|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|']
    byphase = {}
    for path in sorted(root.glob('phase-*.json')):
        phase = json.loads(path.read_text())
        assert phase['status'] == 'complete', path
        r = phase['reconciliation']
        byphase.setdefault(phase['phase'], []).append((phase, r))
        raw = root / f"latency-{phase['phase']}-rep{phase['repetition']}.csv.gz"
        with gzip.open(raw, 'rt') as stream:
            nanos = [int(row['latencyNanos']) for row in csv.DictReader(stream)]
        check(r['endToEndLatency'], nanos, raw)
        assert (r['missing'], r['extra'], r['unsent'], r['duplicateEffects']) == (0, 0, 0, 0), path
        e = r['endToEndLatency']
        lines.append(f"| {phase['phase']} | {phase['repetition']} | {phase['trades']:,} | {r['outboxEvents']:,} | {r['projectionEvents']:,}"
                     f" | {fmt(phase['repairToDrainedSeconds'], 1)} | {r['peakUnsent']:,} | {r['peakUnprocessed']:,}"
                     f" | {r['outboxRetries']:,} | {r['duplicateDeliveryAttempts']:,} | {r['duplicateEffects']}"
                     f" | {fmt(r.get('publishPerSecond'), 1)} | {fmt(e.get('p50Millis'))} | {fmt(e.get('p95Millis'))} | {fmt(e.get('p99Millis'))} |")
    # Median (min-max) across repetitions; no single best run is selected.
    def spread(values):
        values = sorted(values)
        n = len(values)
        median = values[n // 2] if n % 2 else (values[n // 2 - 1] + values[n // 2]) / 2
        return f"{median:,.1f} ({values[0]:,.1f}–{values[-1]:,.1f})"
    lines += ['', '### Median (min–max) across repetitions', '',
              '| Phase | Reps | Repair→drained s | Peak unsent | Peak unprocessed | Outbox retries | Publish/s | E2E P50 ms | E2E P95 ms |',
              '|---|---:|---:|---:|---:|---:|---:|---:|---:|']
    for name, runs in byphase.items():
        pick = lambda f: [f(ph, r) for ph, r in runs if f(ph, r) is not None]
        lines.append(f"| {name} | {len(runs)} | {spread(pick(lambda ph, r: ph['repairToDrainedSeconds']))}"
                     f" | {spread(pick(lambda ph, r: r['peakUnsent']))} | {spread(pick(lambda ph, r: r['peakUnprocessed']))}"
                     f" | {spread(pick(lambda ph, r: r['outboxRetries']))}"
                     f" | {spread(pick(lambda ph, r: r.get('publishPerSecond')) or [0])}"
                     f" | {spread(pick(lambda ph, r: r['endToEndLatency'].get('p50Millis')))}"
                     f" | {spread(pick(lambda ph, r: r['endToEndLatency'].get('p95Millis')))} |")
    return lines


def main():
    t1_root = Path(sys.argv[1] if len(sys.argv) > 1 else 'docs/experiments/results/t1-round1')
    t2_root = Path(sys.argv[2] if len(sys.argv) > 2 else 'docs/experiments/results/t2-round2')
    for root, render in ((t1_root, t1), (t2_root, t2)):
        if not root.is_dir():
            continue
        lines = ['# Generated tables', '', 'Quantiles were recomputed from the raw files in this directory.', ''] + render(root)
        (root / 'tables.md').write_text('\n'.join(lines) + '\n')
        print(f'verified {root}')


if __name__ == '__main__':
    main()
