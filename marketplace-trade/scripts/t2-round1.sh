#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
exec ./mvnw -q -Pt2-round1 -pl marketplace-trade -am verify "$@"
