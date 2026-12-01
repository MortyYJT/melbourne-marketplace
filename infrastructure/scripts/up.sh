#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/common.sh"
if [[ $# == 0 ]]; then set -- core; fi
args=()
for profile in "$@"; do
  case "$profile" in core|search|obs) args+=(--profile "$profile");;
    *) echo "Unknown profile: $profile (choose core, search, obs)" >&2; exit 1;;
  esac
done
compose "${args[@]}" up -d
