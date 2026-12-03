#!/usr/bin/env python3
"""Group Tomcat request-thread park time in T5 JFR recordings by what the thread waited for.

Usage: scripts/t5-jfr-parks.py OUTPUT.csv RECORDING.jfr...   (needs $JAVA_HOME/bin/jfr)
"""
import csv
import json
import os
import subprocess
import sys
from collections import defaultdict
from pathlib import Path

CAUSES = (
    ('hikari-acquire', 'com.zaxxer.hikari.pool.HikariPool.getConnection'),
    ('single-flight-join', 'com.melbournemarketplace.listing.ListingDetailCache.get'),
    ('idle-worker', 'org.apache.tomcat.util.threads.TaskQueue'),
)


def seconds(value):
    # JFR JSON durations look like "PT1.234S".
    return float(value[2:-1]) if value.startswith('PT') and value.endswith('S') else 0.0


def cause(frames):
    # JFR JSON uses internal class names (a/b/C); compare in dotted form.
    names = [f"{f['method']['type']['name'].replace('/', '.')}.{f['method']['name']}" for f in frames]
    for label, marker in CAUSES:
        if any(name.startswith(marker) for name in names):
            return label
    return 'other'


def main(output, recordings):
    jfr = Path(os.environ['JAVA_HOME']) / 'bin' / 'jfr'
    with open(output, 'w', newline='') as handle:
        writer = csv.writer(handle)
        writer.writerow(['recording', 'cause', 'park_events', 'park_seconds', 'max_park_seconds'])
        for recording in recordings:
            raw = subprocess.run([str(jfr), 'print', '--json', '--stack-depth', '64', '--events', 'jdk.ThreadPark',
                                  recording], check=True, capture_output=True, text=True).stdout
            totals = defaultdict(lambda: [0, 0.0, 0.0])
            for event in json.loads(raw)['recording']['events']:
                thread = (event['values'].get('eventThread') or {}).get('javaName') or ''
                if not thread.startswith('http-nio'):
                    continue
                duration = seconds(event['values']['duration'])
                total = totals[cause(event['values']['stackTrace']['frames'])]
                total[0] += 1
                total[1] += duration
                total[2] = max(total[2], duration)
            for label, (count, park, longest) in sorted(totals.items()):
                writer.writerow([Path(recording).name, label, count, f'{park:.3f}', f'{longest:.3f}'])


if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2:])
