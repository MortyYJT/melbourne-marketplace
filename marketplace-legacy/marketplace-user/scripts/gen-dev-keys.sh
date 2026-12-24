#!/usr/bin/env bash
set -euo pipefail
umask 077
key_dir="$(cd "$(dirname "$0")/.." && pwd)/.local/keys"
mkdir -p "$key_dir"
if [[ -e "$key_dir/user-private.pem" || -e "$key_dir/user-public.pem" ]]; then
  echo 'Keys already exist; refusing to replace a signing identity.' >&2
  exit 1
fi
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$key_dir/user-private.pem"
openssl pkey -in "$key_dir/user-private.pem" -pubout -out "$key_dir/user-public.pem"
echo 'Created development keys in marketplace-user/.local/keys (git-ignored).'
