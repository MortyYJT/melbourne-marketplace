#!/usr/bin/env bash
# T2 round 2: scale toward 100,000 outbox events plus the PRD fault list (opt-in; not part of verify).
# Uses fixed loopback ports 39876/33909/33911 (not OutboxMqIT's 19876/11909/11911) and needs an
# exclusive machine window. Extra -D options pass through, e.g.
#   -Dt2.phases=scale,broker-down -Dt2.reps=1 -Dt2.scaleEvents=7000 -Dt2.output=target/t2-pilot
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/jdks/temurin-21/Contents/Home}"
for port in 39876 33909 33911; do
    if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then echo "Port $port is in use" >&2; exit 2; fi
done
# run.txt goes where the harness writes (paths in -Dt2.output are relative to marketplace-trade/).
# A leftover consumer from an interrupted run keeps competing in the same consumer group (one queue,
# so it can starve the new consumer) and invalidates the run. Refuse to start next to one.
if pgrep -f "marketplace-listing-.*jar|T2PublisherWorker" >/dev/null; then
    echo "A Listing consumer or publisher worker from an earlier run is still alive; stop it first" >&2
    pgrep -fl "marketplace-listing-.*jar|T2PublisherWorker" >&2
    exit 2
fi
out=docs/experiments/results/t2-round2
for arg in "$@"; do
    case "$arg" in -Dt2.output=*) out="marketplace-trade/${arg#-Dt2.output=}" ;; esac
done
# The default cpusets need Docker VM CPUs 0..9.
ncpu=$(docker info --format '{{.NCPU}}')
if [ "$ncpu" -lt 10 ]; then echo "Docker VM has $ncpu CPUs; the default cpusets need 10" >&2; exit 2; fi
mkdir -p "$out" marketplace-trade/target
echo "Foreign load at start (also recorded in environment.json):"
docker ps --format '{{.Names}} {{.Image}}' || true
# The consumer is the packaged Listing service, exactly as deployed.
./mvnw -B -q -pl marketplace-listing -am -DskipTests package
started=$(date -u '+%Y-%m-%dT%H:%M:%SZ'); began=$(date +%s)
set +e
./mvnw -B -pl marketplace-trade -am -Dtest=T2RoundTwoExperiment -Dsurefire.failIfNoSpecifiedTests=false "$@" test 2>&1 \
    | tee marketplace-trade/target/t2-round2-run.log
status=${PIPESTATUS[0]}
set -e
# Ryuk removes the containers a few seconds after the JVM exits; wait before counting leftovers.
for _ in $(seq 1 30); do
    [ "$(docker ps -q --filter label=marketplace.experiment=t2r2 | wc -l | tr -d ' ')" = 0 ] && break
    sleep 1
done
cat > "$out/run.txt" <<RUN
command=scripts/t2-round2.sh${*:+ $*}
started_utc=$started
finished_utc=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
elapsed_wall_seconds=$(( $(date +%s) - began ))
exit_code=$status
leftover_t2r2_containers=$(docker ps -q --filter label=marketplace.experiment=t2r2 | wc -l | tr -d ' ')
RUN
exit "$status"
