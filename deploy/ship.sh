#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

case "${1:-}" in
    '')
        : "${DEPLOY_HOST:?Set DEPLOY_HOST to the SSH destination}"
        : "${EDGE_NETWORK:?Set EDGE_NETWORK to the existing Caddy Docker network}"
        ;;
    --prepare-only) ;;
    *) printf 'Usage: deploy/ship.sh [--prepare-only]\n' >&2; exit 2 ;;
esac

./mvnw -B -q -DskipTests package
mkdir -p deploy/jars
for service in gateway user listing trade; do
    module="marketplace-$service"
    cp "$module/target/$module-0.1.0-SNAPSHOT.jar" "deploy/jars/$module.jar"
done
printf 'Prepared four executable JARs in deploy/jars/.\n'
[ "${1:-}" != --prepare-only ] || exit 0

shell_quote() {
    printf "'"
    printf '%s' "$1" | sed "s/'/'\\\\''/g"
    printf "'"
}

image_tag=$(git rev-parse --short=12 HEAD)
deploy_dir=${DEPLOY_DIR:-'~/marketplace'}
case "$deploy_dir" in
    '~/'*) remote_dir="\"\$HOME\"/$(shell_quote "${deploy_dir#\~/}")" ;;
    *) remote_dir=$(shell_quote "$deploy_dir") ;;
esac

# No source trailing slashes: keep deploy/ and web/ as sibling directories on the server.
rsync -az --delete --exclude '.hallmark/' --exclude '__pycache__/' \
    -e "ssh ${DEPLOY_SSH_OPTS:-}" deploy web "$DEPLOY_HOST:$remote_dir/"
# The server rejects SSH connections opened less than 30 seconds apart.
sleep 30
remote_command="cd $remote_dir && export IMAGE_TAG=$(shell_quote "$image_tag") EDGE_NETWORK=$(shell_quote "$EDGE_NETWORK") && exec sh deploy/deploy.sh"
# SSH options are intentionally split into arguments, never evaluated as shell code.
ssh ${DEPLOY_SSH_OPTS:-} "$DEPLOY_HOST" "$remote_command"
