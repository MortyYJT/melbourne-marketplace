#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
: "${EDGE_NETWORK:?Set EDGE_NETWORK to the existing Caddy Docker network}"
export EDGE_NETWORK
export COMPOSE_PARALLEL_LIMIT=1
printf 'Memory before deployment:\n'
free -h
trap 'printf "Memory after deployment:\n"; free -h' EXIT

git pull --ff-only
export IMAGE_TAG="$(git rev-parse --short=12 HEAD)"
printf 'Building revision %s; previous image tags are retained for rollback.\n' "$IMAGE_TAG"
docker compose -f deploy/compose.server-lite.yaml build
docker compose -f deploy/compose.server-lite.yaml up -d --force-recreate

attempt=0
while [ "$attempt" -lt 60 ]; do
    if health=$(docker compose -f deploy/compose.server-lite.yaml exec -T web \
            wget -qO- -T 5 http://localhost/api/v1/health); then
        if printf '%s' "$health" | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' && \
                ! printf '%s' "$health" | grep -Eq '"status"[[:space:]]*:[[:space:]]*"DOWN"'; then
            printf 'Health: %s\n' "$health"
            docker stats --no-stream $(docker compose -f deploy/compose.server-lite.yaml ps -q)
            exit 0
        fi
    fi
    attempt=$((attempt + 1))
    sleep 2
done
printf 'Services did not become healthy; inspect logs before changing ingress.\n' >&2
docker compose -f deploy/compose.server-lite.yaml logs --tail=80
exit 1
