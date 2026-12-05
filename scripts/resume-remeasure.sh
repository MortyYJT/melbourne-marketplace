#!/bin/sh
# Runs one re-measurement experiment (cache or search) and records portable run metadata.
# Usage: scripts/resume-remeasure.sh cache|search [extra -D properties]
set -eu
cd "$(dirname "$0")/.."
experiment=$1
shift
result_dir=docs/experiments/results/resume-remeasure/$experiment
mkdir -p "$result_dir"
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/jdks/temurin-21/Contents/Home}"
case "$experiment" in
    cache) command="./mvnw -B -Pt3-throughput -pl marketplace-listing -am verify -Dt3.output=../$result_dir" ;;
    search) command="./mvnw -B -Pt4-experiments -pl marketplace-search -am test -Dt4.output=../$result_dir" ;;
    *) echo "unknown experiment: $experiment" >&2; exit 2 ;;
esac
{
    echo "command=$command $*"
    echo "started_utc=$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
    echo "host_loadavg_at_start=$(sysctl -n vm.loadavg)"
    echo "host=$(sysctl -n machdep.cpu.brand_string) logical_cpus=$(sysctl -n hw.logicalcpu) memory_bytes=$(sysctl -n hw.memsize)"
    echo "docker=$(docker info --format 'server={{.ServerVersion}} vm_cpus={{.NCPU}} vm_memory_bytes={{.MemTotal}}')"
    echo "containers_at_start=$(docker ps --format '{{.Image}}' | tr '\n' ' ')"
} > "$result_dir/run.txt"
started=$(date +%s)
if $command "$@" > "$result_dir/build.log" 2>&1; then status=0; else status=$?; fi
{
    echo "finished_utc=$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
    echo "host_loadavg_at_end=$(sysctl -n vm.loadavg)"
    echo "elapsed_wall_seconds=$(( $(date +%s) - started ))"
    echo "exit_code=$status"
} >> "$result_dir/run.txt"
# Keep a portable excerpt; the full build log holds local paths and is not committed.
grep -E '^T3T |^T4 phase|Tests run:|BUILD SUCCESS|BUILD FAILURE|Total time:' "$result_dir/build.log" > "$result_dir/output.txt" || true
cat "$result_dir/run.txt"
exit "$status"
