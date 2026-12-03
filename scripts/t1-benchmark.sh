#!/usr/bin/env bash
# T1 round 1: >=2 Trade JVMs, 10,000 competing requests per repetition (opt-in; not part of verify).
# Needs an exclusive machine window: other load shares the host CPUs and the pinned VM CPUs.
# Extra -D options pass through, e.g. -Dt1.rates=1000,4000 -Dt1.reps=3 -Dt1.output=target/t1-pilot.
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/jdks/temurin-21/Contents/Home}"
# run.txt goes where the harness writes (paths in -Dt1.output are relative to marketplace-trade/).
out=docs/experiments/results/t1-round1
for arg in "$@"; do
    case "$arg" in -Dt1.output=*) out="marketplace-trade/${arg#-Dt1.output=}" ;; esac
done
# The default cpusets need Docker VM CPUs 0..3.
ncpu=$(docker info --format '{{.NCPU}}')
if [ "$ncpu" -lt 4 ]; then echo "Docker VM has $ncpu CPUs; the default cpusets need 4" >&2; exit 2; fi
mkdir -p "$out" marketplace-trade/target
echo "Foreign load at start (also recorded in environment.json):"
docker ps --format '{{.Names}} {{.Image}}' || true
started=$(date -u '+%Y-%m-%dT%H:%M:%SZ'); began=$(date +%s)
set +e
./mvnw -B -pl marketplace-trade -am -Dtest=T1Benchmark -Dsurefire.failIfNoSpecifiedTests=false "$@" test 2>&1 \
    | tee marketplace-trade/target/t1-run.log
status=${PIPESTATUS[0]}
set -e
# Ryuk removes the containers a few seconds after the JVM exits; wait before counting leftovers.
for _ in $(seq 1 30); do
    [ "$(docker ps -q --filter label=marketplace.experiment=t1 | wc -l | tr -d ' ')" = 0 ] && break
    sleep 1
done
cat > "$out/run.txt" <<RUN
command=scripts/t1-benchmark.sh${*:+ $*}
started_utc=$started
finished_utc=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
elapsed_wall_seconds=$(( $(date +%s) - began ))
exit_code=$status
leftover_t1_containers=$(docker ps -q --filter label=marketplace.experiment=t1 | wc -l | tr -d ' ')
RUN
exit "$status"
