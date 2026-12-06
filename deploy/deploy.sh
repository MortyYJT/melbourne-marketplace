#!/bin/sh
set -eu
umask 077
stage=$(cd "$(dirname "$0")/.." && pwd -P)
[ "$(basename "$(dirname "$stage")")" = .staging ] || { echo 'Activate a fresh .staging bundle.' >&2; exit 2; }
root=$(cd "$stage/../.." && pwd -P)
id=$(basename "$stage")
case "$id" in ''|[!a-z0-9]*|*[!a-z0-9_.-]*) echo 'Invalid release ID.' >&2; exit 2 ;; esac
: "${IMAGE_TAG:?Set IMAGE_TAG to the shipped Git revision}"
: "${EDGE_NETWORK:?Set EDGE_NETWORK to the Caddy network}"
case "$EDGE_NETWORK" in *[!A-Za-z0-9_.-]*) echo 'Invalid edge network.' >&2; exit 2 ;; esac
revision=$(cat "$stage/REVISION")
case "$revision" in *[!0-9a-f]*|'') echo 'Invalid revision.' >&2; exit 2 ;; esac
[ "${#revision}" -eq 40 ] && [ "$IMAGE_TAG" = "$(printf '%s' "$revision" | cut -c1-12)" ] || exit 2
(cd "$stage" && sha256sum -c SHA256SUMS)
mkdir -p "$root/releases" "$root/revisions" "$root/attempts"
log="$root/attempts/$id.log"
record() { printf '%s\n' "$*" | tee -a "$log"; }
mkdir "$root/.deploy-lock" || { record 'activation=busy'; exit 1; }
previous=$(readlink "$root/current" || true)
old_previous=$(readlink "$root/previous" || true)
registered=$(readlink "$root/revisions/$revision" || true)
case "$registered" in
    ../releases/*) registered=${registered#../} ;;
    '') ;;
    *) echo 'Invalid revision reference.' >&2; rmdir "$root/.deploy-lock"; exit 2 ;;
esac
for pointer in "$previous" "$old_previous" "$registered"; do
    case "$pointer" in
        '') ;;
        releases/*)
            pointer_id=${pointer#releases/}
            case "$pointer_id" in ''|[!a-z0-9]*|*[!a-z0-9_.-]*) echo 'Invalid recorded release.' >&2; rmdir "$root/.deploy-lock"; exit 2 ;; esac
            ;;
        *) echo 'Unexpected release pointer.' >&2; rmdir "$root/.deploy-lock"; exit 2 ;;
    esac
done
release="$root/releases/$id"
live_touched=false
committed=false
project=${COMPOSE_PROJECT_NAME:-marketplace}
export COMPOSE_PARALLEL_LIMIT=1

compose_release() {
    directory=$1
    shift
    release_edge=$(cat "$directory/EDGE_NETWORK")
    release_edge_cidr=$(docker network inspect "$release_edge" --format '{{(index .IPAM.Config 0).Subnet}}') || return 1
    printf '%s\n' "$release_edge_cidr" | awk -F '[./]' '
        NF != 5 {exit 1}
        {for (i=1; i<=5; i++) if ($i !~ /^[0-9]+$/ || $i > (i==5 ? 32 : 255)) exit 1}
    ' || { echo 'Edge network must have an IPv4 CIDR.' >&2; return 1; }
    MARKETPLACE_SECRETS="$root/secrets" IMAGE_TAG=$(cut -c1-12 "$directory/REVISION") \
    RELEASE_ID=$(basename "$directory") EDGE_NETWORK="$release_edge" EDGE_CIDR="$release_edge_cidr" \
        docker compose -p "$project" -f "$directory/deploy/compose.server-lite.yaml" "$@"
}

provision_service_databases() {
    directory=$1
    # Registered releases from before M2-02 do not need a listing database.
    if grep -Eq 'LISTING_DB_URL|TRADE_DB_URL' "$directory/deploy/compose.server-lite.yaml"; then
        [ -f "$directory/deploy/provision-listing-db.sh" ] || {
            record 'Missing required listing database provisioning script: deploy/provision-listing-db.sh'
            return 1
        }
        compose_release "$directory" up -d --wait postgres
        compose_release "$directory" exec -T postgres sh -s < "$directory/deploy/provision-listing-db.sh"
    fi
}

provision_mq() {
    directory=$1
    # Historical releases without MQ keep their original application-only behavior.
    if grep -q '^  rocketmq-broker:' "$directory/deploy/compose.server-lite.yaml"; then
        recreate=
        if [ -n "$registered" ] && [ -n "$previous" ]; then recreate=--no-recreate; fi
        compose_release "$directory" up -d --wait --wait-timeout 120 $recreate rocketmq-namesrv rocketmq-broker
        for topic in trade_listing_tradability_v1 trade_lifecycle_v1 trade_expiration_v1; do
            # mqadmin exits after each idempotent update; no extra resident JVM.
            compose_release "$directory" exec -T rocketmq-broker env \
                'JAVA_OPT_EXT=-Xms16m -Xmx32m -Xmn8m -XX:MaxDirectMemorySize=16m -XX:ActiveProcessorCount=1' \
                sh mqadmin updateTopic -n rocketmq-namesrv:9876 -b rocketmq-broker:10911 -t "$topic" -r 1 -w 1
        done
    fi
}

image_name() {
    if [ "$2" = web ]; then
        sed -n 's/^    image: \(nginx:.*\)$/\1/p' "$1/deploy/compose.server-lite.yaml"
    elif [ "$2" = postgres ] || [ "$2" = redis ] || [ "$2" = cache-redis ] || [ "$2" = rocketmq-namesrv ] || [ "$2" = rocketmq-broker ]; then
        sed -n "/^  $2:/,/^  [a-z]/s/^    image: \(.*\)$/\1/p" "$1/deploy/compose.server-lite.yaml"
    else
        printf 'marketplace/%s/%s:%s' "$(basename "$1")" "$2" "$(cut -c1-12 "$1/REVISION")"
    fi
}

save_image_ids() {
    directory=$1
    for service in gateway user listing trade web postgres redis cache-redis rocketmq-namesrv rocketmq-broker; do
        reference=$(image_name "$directory" "$service")
        [ -n "$reference" ] || continue
        image=$(docker image inspect "$reference" --format '{{.Id}}') || return 1
        [ -n "$image" ] || return 1
        printf '%s %s\n' "$service" "$image"
    done
}

verify_image_ids() {
    directory=$1
    while read -r service expected; do
        actual=$(docker image inspect "$(image_name "$directory" "$service")" --format '{{.Id}}') || return 1
        [ "$actual" = "$expected" ] || return 1
    done < "$directory/IMAGE_IDS"
}

ensure_web_image() {
    for service in web postgres redis cache-redis rocketmq-namesrv rocketmq-broker; do
        image=$(image_name "$1" "$service")
        if [ -n "$image" ] && ! docker image inspect "$image" >/dev/null 2>&1; then
            compose_release "$1" pull "$service"
        fi
    done
}

verify_running_images() {
    directory=$1
    while read -r service expected; do
        if [ "${2:-all}" = applications ]; then
            case "$service" in postgres|redis|cache-redis|rocketmq-namesrv|rocketmq-broker) continue ;; esac
        fi
        container=$(compose_release "$directory" ps -q "$service") || return 1
        [ -n "$container" ] || return 1
        actual=$(docker inspect --format '{{.Image}}' "$container") || return 1
        [ "$actual" = "$expected" ] || return 1
    done < "$directory/IMAGE_IDS"
}

healthy() {
    directory=$1
    count=0
    while [ "$count" -lt "${HEALTH_ATTEMPTS:-60}" ]; do
        if health=$(compose_release "$directory" exec -T web wget -qO- -T 5 http://localhost/api/v1/health); then
            if printf '%s' "$health" | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' && \
                    ! printf '%s' "$health" | grep -Eq '"status"[[:space:]]*:[[:space:]]*"DOWN"'; then
                record "health=$health"
                return 0
            fi
        fi
        count=$((count + 1))
        sleep 2
    done
    return 1
}

replace_pointer() {
    name=$1
    target=$2
    if [ -z "$target" ]; then
        if [ -L "$root/$name" ]; then rm "$root/$name"; fi
        return
    fi
    temporary=$(mktemp -d "$root/.pointer.XXXXXXXX") || return 1
    ln -s "$target" "$temporary/link" || return 1
    # Both forms replace a symlink itself, rather than moving into its target directory.
    case "$(uname -s)" in
        Darwin) mv -fh "$temporary/link" "$root/$name" || return 1 ;;
        *) mv -Tf "$temporary/link" "$root/$name" || return 1 ;;
    esac
    rmdir "$temporary"
}

finish() {
    status=$?
    trap - EXIT INT TERM
    set +e
    if [ "$live_touched" = true ] && [ "$committed" = false ]; then
        record 'activation=failed; restoring previous deployment'
        if [ -n "$previous" ] && grep -q '^  postgres:' "$release/deploy/compose.server-lite.yaml"; then
            compose_release "$release" stop web gateway user listing trade
        else
            compose_release "$release" down
        fi
        cleaned=$?
        if [ -n "$previous" ]; then
            if verify_image_ids "$root/$previous" && compose_release "$root/$previous" up -d --no-build --pull never --no-deps web gateway user listing trade && healthy "$root/$previous" && verify_running_images "$root/$previous" applications; then
                rollback_result=restored
            else
                rollback_result=failed
            fi
        elif [ "$cleaned" -eq 0 ]; then
            rollback_result=first-deploy-cleaned
        else
            rollback_result=failed
        fi
        if ! replace_pointer current "$previous"; then rollback_result=failed; fi
        if ! replace_pointer previous "$old_previous"; then rollback_result=failed; fi
        record "rollback=$rollback_result"
    fi
    if [ "$status" -ne 0 ] && [ "$live_touched" = false ]; then
        record 'activation=failed; rollback=not-needed; live deployment untouched'
    fi
    rmdir "$root/.deploy-lock"
    printf 'Memory after deployment:\n'
    free -h
    exit "$status"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
printf 'Memory before deployment:\n'
free -h
record "attempt=$id revision=$revision"
if grep -q '^  postgres:' "$stage/deploy/compose.server-lite.yaml"; then
    sh "$stage/deploy/init-secrets.sh" "$root/secrets"
    # Init belongs to the persistent database, not to a replaceable release.
    if [ ! -f "$root/postgres-init.sh" ]; then
        cp "$stage/deploy/postgres-init.sh" "$root/postgres-init.sh"
        chmod 555 "$root/postgres-init.sh"
    fi
fi
# Bind even a build-failing upload, so a later retry cannot change that revision's payload.
fingerprint="$(sha256sum "$stage/SHA256SUMS" | cut -d ' ' -f1):$EDGE_NETWORK"
identity="$root/revisions/$revision.payload"
if [ -e "$identity" ]; then
    [ "$(cat "$identity")" = "$fingerprint" ] || { record 'revision-conflict=payload-or-network'; exit 1; }
else
    printf '%s\n' "$fingerprint" > "$identity"
    chmod a-w "$identity"
fi
printf '%s\n' "$EDGE_NETWORK" > "$stage/EDGE_NETWORK"
if [ -z "$previous" ]; then
    existing=$(compose_release "$stage" ps -aq)
    networks=$(docker network ls -q --filter "label=com.docker.compose.project=$project")
    if [ -n "$existing$networks" ]; then
        record 'activation=refused; unmanaged project containers or networks exist'
        exit 1
    fi
fi
if [ -n "$registered" ]; then
    release="$root/$registered"
    if ! cmp -s "$stage/SHA256SUMS" "$release/SHA256SUMS" || [ "$EDGE_NETWORK" != "$(cat "$release/EDGE_NETWORK")" ]; then
        record 'revision-conflict=payload-or-network; live deployment untouched'
        exit 1
    fi
    ensure_web_image "$release"
    verify_image_ids "$release"
    if [ "$previous" = "$registered" ]; then
        live_touched=true
        provision_service_databases "$release"
        provision_mq "$release"
        compose_release "$release" up -d --no-build --pull never --no-deps web gateway user listing trade
        healthy "$release"
        verify_running_images "$release" applications
        record 'activation=reused-current; current and previous unchanged'
        committed=true
        exit 0
    fi
    record "activation=reusing-complete-release $registered"
else
    [ ! -e "$release" ] || { record 'activation=refused; release already exists'; exit 1; }
    ensure_web_image "$stage"
    compose_release "$stage" build
    save_image_ids "$stage" > "$stage/IMAGE_IDS"
    mv "$stage" "$release"
    chmod -R a-w "$release"
    replace_pointer "revisions/$revision" "../releases/$id"
fi
live_touched=true
provision_service_databases "$release"
provision_mq "$release"
running_scope=all
if [ -n "$registered" ] && [ -n "$previous" ]; then
    running_scope=applications
    compose_release "$release" up -d --no-build --pull never --no-deps web gateway user listing trade
else
    compose_release "$release" up -d --no-build --pull never
fi
healthy "$release"
verify_running_images "$release" "$running_scope"
containers=$(compose_release "$release" ps -q)
docker stats --no-stream $containers || record 'memory-stats=unavailable'
replace_pointer previous "$previous"
replace_pointer current "releases/$(basename "$release")"
record 'activation=healthy; current updated'
committed=true

# Retention (owner rule, 2026-12-06): only the current and previous releases and their images stay on the server.
# Best effort after the commit: a failure here is logged and never fails or rolls back a healthy activation.
# revisions/<sha>.payload files stay (tiny, they keep a re-shipped revision's identity check); links to a removed
# release go, so shipping that revision again builds a fresh release.
prune_releases() {
    keep_current=$(basename "$release")
    keep_previous=$(basename "${previous:-none}")
    for directory in "$root"/releases/*; do
        [ -d "$directory" ] || continue
        old=$(basename "$directory")
        case "$old" in "$keep_current"|"$keep_previous") continue ;; esac
        docker images --format '{{.Repository}}:{{.Tag}}' | grep "^marketplace/$old/" | xargs -r docker rmi >/dev/null || return 1
        chmod -R u+w "$directory" && rm -r "$directory" || return 1
        record "pruned=releases/$old"
    done
    for link in "$root"/revisions/*; do
        [ -L "$link" ] && [ ! -e "$link" ] && rm "$link"
    done
    return 0
}
prune_releases || record 'prune=failed; old releases kept'
