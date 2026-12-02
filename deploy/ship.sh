#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

case "${1:-}" in
    '')
        : "${DEPLOY_HOST:?Set DEPLOY_HOST to the SSH destination}"
        : "${EDGE_NETWORK:?Set EDGE_NETWORK to the existing Caddy Docker network}"
        case "$DEPLOY_HOST" in -*|*[!A-Za-z0-9_.@-]*) echo 'Use an SSH alias, DNS name or IPv4 destination.' >&2; exit 2 ;; esac
        case "$EDGE_NETWORK" in ''|*[!A-Za-z0-9_.-]*) echo 'Invalid edge network name.' >&2; exit 2 ;; esac
        ;;
    --prepare-only) ;;
    *) echo 'Usage: deploy/ship.sh [--prepare-only]' >&2; exit 2 ;;
esac

deploy_dir=${DEPLOY_DIR:-marketplace}
case "$deploy_dir" in ''|/|*/|*//*|*[!A-Za-z0-9_./-]*) echo 'Unsupported deployment path.' >&2; exit 2 ;; esac
# Restrict components instead of relying on remote-shell expansion or rsync quoting.
components=${deploy_dir#/}
old_ifs=$IFS
IFS=/
for component in $components; do
    case "$component" in ''|[!A-Za-z0-9_]*|.|..) echo 'Unsupported deployment path component.' >&2; exit 2 ;; esac
done
IFS=$old_ifs

revision=$(git rev-parse HEAD)
commit_time=$(git show -s --format=%ct "$revision")
image_tag=$(printf '%s' "$revision" | cut -c1-12)
work=$(mktemp -d "${TMPDIR:-/tmp}/marketplace-ship.XXXXXXXX")
trap 'rm -r "$work"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
attempt=$(printf '%s-%s' "$image_tag" "${work##*/}" | tr '[:upper:]' '[:lower:]')
mkdir "$work/source"
mkdir -m 700 "$work/payload"
git archive --format=tar "$revision" -o "$work/source.tar"
tar -xf "$work/source.tar" -C "$work/source"
# Stable archive timestamps make clean builds of the same revision byte-identical.
(cd "$work/source" && MAVEN_ARGS="${MAVEN_ARGS:-} -Dproject.build.outputTimestamp=$commit_time" \
    ./mvnw -B -q -DskipTests clean package)
payload="$work/payload"
mkdir -p "$payload/deploy/jars"
# Only runtime files enter the bundle; tests, local configuration and build scratch stay local.
for file in Dockerfile.runtime .dockerignore compose.server-lite.yaml nginx.conf deploy.sh init-secrets.sh postgres-init.sh provision-listing-db.sh rocketmq-broker.conf; do
    cp "$work/source/deploy/$file" "$payload/deploy/$file"
done
cp -R "$work/source/web" "$payload/web"
for service in gateway user listing trade; do
    module="marketplace-$service"
    cp "$work/source/$module/target/$module-0.1.0-SNAPSHOT.jar" "$payload/deploy/jars/$module.jar"
done
printf '%s\n' "$revision" > "$payload/REVISION"
(cd "$payload" && find REVISION deploy web -type f -exec shasum -a 256 {} + > SHA256SUMS && \
    LC_ALL=C sort -o SHA256SUMS SHA256SUMS)

if [ "${1:-}" = --prepare-only ]; then
    mkdir -p deploy/prepared
    mv "$payload" "deploy/prepared/$attempt"
    printf 'Prepared bundle: %s/deploy/prepared/%s\n' "$PWD" "$attempt"
    exit 0
fi

stage="$deploy_dir/.staging/$attempt"
# mkdir without -p for the attempt refuses collisions, including retries of the same revision.
receiver="set -eu; umask 077; cd \"\$HOME\"; mkdir -p '$deploy_dir/.staging'; mkdir -m 700 '$stage'; exec rsync"
rsync -az --delete --rsync-path "$receiver" -e "ssh ${DEPLOY_SSH_OPTS:-}" \
    "$payload/" "$DEPLOY_HOST:$stage/"
sleep 30
# Validated paths/names contain no shell metacharacters; SSH options are split, never eval'd.
ssh ${DEPLOY_SSH_OPTS:-} "$DEPLOY_HOST" \
    "cd \"\$HOME\" && export IMAGE_TAG='$image_tag' EDGE_NETWORK='$EDGE_NETWORK' && exec sh '$stage/deploy/deploy.sh'"
