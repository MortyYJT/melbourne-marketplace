#!/bin/sh
# Opt-in T5 experiments (local only; never point at the shared server).
# Usage: scripts/t5-governance.sh [--smoke] [--jfr] [--suite=matrix|algorithms|threads] [--faults=a,b] [--repeats=n] [--out=dir]
set -eu
cd "$(dirname "$0")/.."
: "${JAVA_HOME:?Set JAVA_HOME to JDK 21}"
suite=matrix out=
for arg in "$@"; do
  case "$arg" in
    --smoke) out=${out:-smoke} ;;
    --suite=*) suite=${arg#--suite=} ;;
    --out=*) out=${arg#--out=} ;;
  esac
done
result_dir=docs/experiments/results/t5-governance/${out:-$suite}
mkdir -p "$result_dir" target
# Only this standalone main runs experiments; default verify merely compiles the helpers.
./mvnw -B -pl marketplace-gateway,marketplace-listing,marketplace-trade -am -DskipTests package > target/t5-build.log 2>&1
./mvnw -B -pl marketplace-trade -am -DskipTests package dependency:build-classpath \
  -Dmdep.includeScope=test -Dmdep.outputFile=target/t5-classpath.txt >> target/t5-build.log 2>&1
classpath="marketplace-trade/target/test-classes:marketplace-trade/target/classes:$(cat marketplace-trade/target/t5-classpath.txt)"
started=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
"$JAVA_HOME/bin/java" -Xmx512m -XX:ActiveProcessorCount=4 -cp "$classpath" \
  com.melbournemarketplace.trade.t5.T5Experiment "$@" > "target/t5-run-$(basename "${out:-$suite}").log" 2>&1
{
  printf 'started_utc=%s\nfinished_utc=%s\n' "$started" "$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
  printf 'git_head=%s\n' "$(git rev-parse --short HEAD)"
  docker info --format 'docker_server={{.ServerVersion}} vm_cpus={{.NCPU}} vm_memory_bytes={{.MemTotal}}'
  printf 'host_cpu=%s host_cpus=%s host_memory_bytes=%s\n' "$(sysctl -n machdep.cpu.brand_string)" "$(sysctl -n hw.ncpu)" "$(sysctl -n hw.memsize)"
  printf 'host_os=%s\n' "$(sw_vers -productVersion 2>/dev/null || uname -r)"
} >> "$result_dir/environment.txt"
python3 scripts/t5-report.py "$result_dir"
# Raw per-operation files are large; keep them gzipped (the report reads either form).
for raw in requests.csv algorithms.csv; do
  if [ -f "$result_dir/$raw" ]; then gzip -9f "$result_dir/$raw"; fi
done
