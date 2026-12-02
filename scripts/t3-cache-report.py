#!/usr/bin/env python3
"""Summarize recorded T3 measurements; audit counts/percentiles against raw reads."""
import csv
import gzip
import math
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RESULT = ROOT / 'docs/experiments/results/t3-cache'
rows = list(csv.DictReader((RESULT / 'measurements.csv').open()))
assert len(rows) == 60, f'Expected the complete 60-case matrix, got {len(rows)}'
raw = defaultdict(list)
with gzip.open(RESULT / 'reads.csv.gz', 'rt') as stream:
    for read in csv.DictReader(stream):
        raw[read['run']].append(read)
for row in rows:
    observed = raw[row['run']]
    assert len(observed) == int(row['reads'])
    assert sum(r['l1'] == 'true' for r in observed) == int(row['l1_hits'])
    assert sum(r['l2'] == 'true' for r in observed) == int(row['l2_hits'])
    ordered = sorted(int(r['latency_ns']) / 1e6 for r in observed)
    for percentile in (50, 95, 99):
        actual = ordered[math.ceil(len(ordered) * percentile / 100) - 1]
        assert abs(actual - float(row[f'p{percentile}_ms'])) < .001


def span(group, field, decimals=0):
    values = [float(row[field]) for row in group]
    return f'{min(values):.{decimals}f}–{max(values):.{decimals}f}'


def fraction(group, field):
    return 100 * sum(int(row[field]) for row in group) / sum(int(row['reads']) for row in group)


text = ['Formal matrix: **60 cases**, '
        f'**{sum(int(r["reads"]) for r in rows):,} reads** and '
        f'**{sum(int(r["writes"]) for r in rows):,} committed fixture writes**. '
        'All recorded request/write error counters are measured, not literal CSV zeros.\n',
        'Baseline hit fractions are weighted across two repetitions; other cells are '
        'the minimum–maximum of the two run-level values. Latencies are milliseconds.\n',
        '| Group / distribution | L1 % | L2 % | SELECTs | Redis commands | P50 ms | P99 ms | achieved reads/s |',
        '| --- | ---: | ---: | --- | --- | --- | --- | --- |']
for group in 'ABCDE':
    for distribution in ('uniform', 'zipf'):
        selected = [r for r in rows if r['group'] == group and r['distribution'] == distribution and r['fault'] == 'baseline']
        text.append(f'| {group} / {distribution} | {fraction(selected,"l1_hits"):.1f} | {fraction(selected,"l2_hits"):.1f} | '
                    f'{span(selected,"selects")} | {span(selected,"redis_commands")} | {span(selected,"p50_ms",3)} | '
                    f'{span(selected,"p99_ms",3)} | {span(selected,"throughput_rps",1)} |')
text.extend(['\nFault performance: ranges across uniform and Zipf runs (one observation each). '
             'Every individual P50/P95/P99, hit numerator, SELECT and Redis count is in the CSV.\n',
             '| Group / fault | L1 % | L2 % | SELECTs | Redis commands | P50 ms | P99 ms |',
             '| --- | ---: | ---: | --- | --- | --- | --- |'])
for group in 'ABCDE':
    for fault in ('backfill','lost-invalidation','avalanche','redis-paused'):
        selected = [r for r in rows if r['group'] == group and r['fault'] == fault]
        text.append(f'| {group} / {fault} | {fraction(selected,"l1_hits"):.1f} | {fraction(selected,"l2_hits"):.1f} | '
                    f'{span(selected,"selects")} | {span(selected,"redis_commands")} | {span(selected,"p50_ms",3)} | {span(selected,"p99_ms",3)} |')
text.extend(['\nCorrectness: maximum windows across both distributions; regression/error counts '
             'are totals. “Post-start” means start at/after the first missing commit millisecond; '
             'equal-millisecond starts are ambiguous. The controlled held read is known by its '
             'latch to start before commit, even when timestamps tie.\n',
             '| Group / fault | stale reads % | max all / post-start ms | regressions >7 s all / post-start | errors |',
             '| --- | ---: | --- | --- | ---: |'])
for group in 'ABCDE':
    for fault in ('backfill','lost-invalidation','avalanche','redis-paused'):
        selected = [r for r in rows if r['group'] == group and r['fault'] == fault]
        text.append(f'| {group} / {fault} | {fraction(selected,"stale_reads"):.2f} | '
                    f'{max(int(r["max_stale_ms"]) for r in selected)} / {max(int(r["max_postcommit_stale_ms"]) for r in selected)} | '
                    f'{sum(int(r["regressions_over_7s"]) for r in selected)} / {sum(int(r["postcommit_regressions_over_7s"]) for r in selected)} | '
                    f'{sum(int(r["errors"]) for r in selected)} |')
report = '\n'.join(text)+'\n'
p = ROOT / 'docs/experiments/t3-cache.md'
body = p.read_text()
start = body.index('<!-- RESULTS -->')
end = body.index('<!-- END RESULTS -->', start)
p.write_text(body[:start] + '<!-- RESULTS -->\n\n' + report + body[end:])
(RESULT / 'audit.txt').write_text(f'PASS: {len(rows)} cases; {sum(len(v) for v in raw.values())} raw reads; all hit counts and nearest-rank P50/P95/P99 match measurements.csv\n')
print(report)
