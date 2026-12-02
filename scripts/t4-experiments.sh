#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/jdks/temurin-21/Contents/Home}"
mkdir -p marketplace-search/target
./mvnw -B -pl marketplace-search -am -Pt4-experiments "$@" test 2>&1 | tee marketplace-search/target/t4-run.log
