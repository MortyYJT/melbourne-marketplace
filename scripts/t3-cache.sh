#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
result_dir=docs/experiments/results/t3-cache
mkdir -p "$result_dir"
# Remove only this harness's generated outputs so a failed rerun cannot retain old results.
python3 - "$result_dir" <<'PY_CLEAN'
import pathlib, sys
root=pathlib.Path(sys.argv[1])
for name in ('measurements.csv','reads.csv','reads.csv.gz','writes.csv','writes.csv.gz',
             'key-writes.csv','hot-rebuild.csv','negative-placement.csv','environment.txt',
             'run.txt','output.txt','audit.txt','clock.txt'):
    (root/name).unlink(missing_ok=True)
PY_CLEAN
started_utc=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
started_seconds=$(date +%s)
if ./mvnw -B -Pt3-cache -pl marketplace-listing -am verify "$@" > "$result_dir/build.log" 2>&1; then
    run_status=0
else
    run_status=$?
fi
finished_seconds=$(date +%s)
cat > "$result_dir/run.txt" <<RUN
command=./mvnw -B -Pt3-cache -pl marketplace-listing -am verify${*:+ $*}
started_utc=$started_utc
finished_utc=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
elapsed_wall_seconds=$((finished_seconds - started_seconds))
exit_code=$run_status
RUN
if [ -f "$result_dir/environment.txt" ]; then
    docker info --format 'docker_server={{.ServerVersion}} vm_cpus={{.NCPU}} vm_memory_bytes={{.MemTotal}}' >> "$result_dir/environment.txt"
    uname -m >> "$result_dir/environment.txt"
fi
python3 - "$result_dir" <<'PY'
import gzip, pathlib, sys
root=pathlib.Path(sys.argv[1])
for name in ('reads.csv','writes.csv'):
    source=root/name
    if source.exists():
        with gzip.open(str(source)+'.gz','wb') as out:
            out.write(source.read_bytes())
        source.unlink()
# Keep a portable output excerpt instead of local paths/long structured stack traces.
log=root/'build.log'
lines=log.read_text().splitlines()
(root/'output.txt').write_text('\n'.join(s for s in lines if s.startswith('T3 ') or s.startswith('[INFO] Tests run:') or 'BUILD SUCCESS' in s or 'BUILD FAILURE' in s or 'Total time:' in s)+'\n')
PY
cat "$result_dir/run.txt"
tail -12 "$result_dir/build.log"
exit "$run_status"
