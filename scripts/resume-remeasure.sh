#!/bin/sh
# Runs one re-measurement experiment (cache or search) and records portable run metadata.
# Usage: scripts/resume-remeasure.sh cache|search [extra -D properties]
set -eu
cd "$(dirname "$0")/.."
experiment=$1
shift
result_dir=docs/experiments/results/${RESULT_ROOT:-resume-remeasure}/$experiment
mkdir -p "$result_dir"
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/jdks/temurin-21/Contents/Home}"
case "$experiment" in
    cache-http*)
        # The service and generator containers run from these classes and copied dependency jars.
        ./mvnw -B -q -pl marketplace-listing -am -DskipTests package dependency:copy-dependencies \
            -DincludeScope=test -DoutputDirectory=target/t3http-lib > /dev/null
        command="./mvnw -B -Pt3-http -pl marketplace-listing -am verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dt3h.output=../$result_dir" ;;
    governance*) command="scripts/t5-governance.sh --out=../${RESULT_ROOT:-resume-remeasure}/$experiment" ;;
    cache*) command="./mvnw -B -Pt3-throughput -pl marketplace-listing -am verify -Dt3.output=../$result_dir" ;;
    search*) command="./mvnw -B -Pt4-experiments -pl marketplace-search -am test -Dt4.output=../$result_dir" ;;
    *) echo "unknown experiment: $experiment" >&2; exit 2 ;;
esac
{
    echo "command=$command $*"
    echo "started_utc=$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
    echo "host_loadavg_at_start=$(sysctl -n vm.loadavg)"
    echo "host=$(sysctl -n machdep.cpu.brand_string) logical_cpus=$(sysctl -n hw.logicalcpu) memory_bytes=$(sysctl -n hw.memsize)"
    echo "docker=$(docker info --format 'server={{.ServerVersion}} vm_cpus={{.NCPU}} vm_memory_bytes={{.MemTotal}}')"
    echo "kern_waketime_at_start=$(sysctl -n kern.waketime)"
    echo "containers_at_start=$(docker ps --format '{{.Image}}' | tr '\n' ' ')"
} > "$result_dir/run.txt"
started=$(date +%s)
# Background observer: every 15 s, host load, non-Testcontainers containers and the busiest
# host processes, so foreign load during a run is visible afterwards. Process names are
# reduced to java/python/docker/docker-vm/other: the results are public and must not list
# the desktop apps of the machine that ran them.
(
    while :; do
        printf '%s load=%s foreign_containers=[%s] top=[%s]\n' "$(date -u '+%H:%M:%S')" \
            "$(sysctl -n vm.loadavg | tr -d '{}' | awk '{print $1}')" \
            "$(docker ps --format '{{.Names}} {{.Label "org.testcontainers"}}' | awk '$2=="" {printf "%s ", $1}')" \
            "$(ps -Ao pcpu=,comm= -r | head -5 | awk '{n=$2; sub(".*/","",n)
                if (n=="com.docker.backend" || n=="Docker") n="docker"
                else if (n=="com.apple.Virtualization.VirtualMachine") n="docker-vm"
                else if (n!="java" && n!="python" && n!="docker" && n!="yes") n="other"
                printf "%s:%s ", n, $1}')"
        sleep 15
    done
) > "$result_dir/observer.txt" 2>&1 &
observer=$!
trap 'kill $observer 2>/dev/null || true' EXIT
# Keep the Mac awake: an idle sleep in the first attempt froze the run for 15 minutes.
if caffeinate -i -s -m $command "$@" > "$result_dir/build.log" 2>&1; then status=0; else status=$?; fi
{
    echo "finished_utc=$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
    echo "host_loadavg_at_end=$(sysctl -n vm.loadavg)"
    echo "elapsed_wall_seconds=$(( $(date +%s) - started ))"
    echo "kern_sleeptime_at_end=$(sysctl -n kern.sleeptime)"
    echo "kern_waketime_at_end=$(sysctl -n kern.waketime)"
    echo "exit_code=$status"
} >> "$result_dir/run.txt"
# Keep a portable excerpt; the full build log holds local paths and is not committed.
grep -E '^T3T |^T3H |^T5 RUN|^T4 phase|Tests run:|BUILD SUCCESS|BUILD FAILURE|Total time:' "$result_dir/build.log" > "$result_dir/output.txt" || true
cat "$result_dir/run.txt"
exit "$status"
