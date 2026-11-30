#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/common.sh"
# Keep named volumes; resetting data is a separate, explicit command.
compose --profile core --profile search --profile obs down
