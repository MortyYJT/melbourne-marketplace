#!/usr/bin/env python3
"""Group Tomcat request threads in `jcmd Thread.print` dumps by what they wait on and where.

Usage: scripts/t5-thread-dump.py OUTPUT.csv DUMP.txt...
"""
import csv
import sys
from collections import Counter
from pathlib import Path


def classify(frames):
    if any('HikariPool.getConnection' in f for f in frames):
        return 'hikari-acquire'
    if any(f.startswith('org.postgresql.core') for f in frames):
        return 'postgres-io'
    if any('CompletableFuture.join' in f for f in frames):
        return 'future-join'
    if any('TaskQueue.take' in f or 'TaskQueue.poll' in f for f in frames):
        return 'idle-worker'
    return 'other'


def main(output, dumps):
    with open(output, 'w', newline='') as handle:
        writer = csv.writer(handle)
        writer.writerow(['dump', 'wait', 'application_frames', 'threads'])
        for dump in dumps:
            counts = Counter()
            for block in Path(dump).read_text().split('\n\n'):
                if not block.lstrip().startswith('"http-nio'):
                    continue
                frames = [line.strip()[3:].split('(')[0] for line in block.splitlines() if line.strip().startswith('at ')]
                app = [f.rsplit('.', 2)[-2] + '.' + f.rsplit('.', 1)[-1]
                       for f in frames if f.startswith('com.melbournemarketplace') and '$$' not in f][:2]
                counts[(classify(frames), ' <- '.join(app))] += 1
            for (wait, app), threads in counts.most_common():
                writer.writerow([Path(dump).name, wait, app, threads])


if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2:])
