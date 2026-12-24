#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
result_dir=docs/experiments/results/t2-round1
mkdir -p "$result_dir"
started_utc=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
started_seconds=$(date +%s)
if ../mvnw -f pom.xml -q -Pt2-round1 -pl marketplace-trade -am verify "$@"; then
    run_status=0
else
    run_status=$?
fi
finished_utc=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
finished_seconds=$(date +%s)
cat > "$result_dir/run.txt" <<RUN
command=../mvnw -f pom.xml -q -Pt2-round1 -pl marketplace-trade -am verify
started_utc=$started_utc
finished_utc=$finished_utc
elapsed_wall_seconds=$((finished_seconds - started_seconds))
exit_code=$run_status
RUN
exit "$run_status"
