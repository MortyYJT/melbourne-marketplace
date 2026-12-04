#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
# Match the project's local JDK convention; other systems can set JAVA_HOME.
if [ -z "${JAVA_HOME:-}" ] && [ -d "$HOME/.local/jdks/temurin-21/Contents/Home" ]; then
    export JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home"
fi
./mvnw -B -DskipTests package
mkdir -p scripts/target/runtime/jars
cp deploy/Dockerfile.runtime scripts/target/runtime/
for service in gateway user listing trade; do
    cp "marketplace-$service/target/marketplace-$service-0.1.0-SNAPSHOT.jar" "scripts/target/runtime/jars/marketplace-$service.jar"
done
cp deploy/postgres-init.sh scripts/target/postgres-init.sh
sh deploy/init-secrets.sh "$PWD/scripts/target/secrets"
python3 scripts/dev-config.py
scripts/dev-compose.sh up -d --wait --wait-timeout 120 postgres redis cache-redis rocketmq-namesrv rocketmq-broker
scripts/dev-compose.sh exec -T postgres sh -s < deploy/provision-listing-db.sh
for topic in trade_listing_tradability_v1 trade_lifecycle_v1 trade_expiration_v1; do
    scripts/dev-compose.sh exec -T rocketmq-broker env \
        'JAVA_OPT_EXT=-Xms16m -Xmx32m -Xmn8m -XX:MaxDirectMemorySize=16m -XX:ActiveProcessorCount=1' \
        sh mqadmin updateTopic -n rocketmq-namesrv:9876 -b rocketmq-broker:10911 -t "$topic" -r 1 -w 1
done
scripts/dev-compose.sh up -d --build
base="http://localhost:${DEV_PORT:-8088}"
for attempt in $(seq 1 90); do
    if curl -fsS --max-time 5 "$base/api/v1/health" | python3 -c 'import json,sys; sys.exit(0 if json.load(sys.stdin)["status"]=="UP" else 1)' 2>/dev/null; then
        printf '\nMarketplace ready: %s/ (old demo: %s/demo.html)\nStop: scripts/dev-compose.sh down\n' "$base" "$base"
        exit 0
    fi
    sleep 2
done
printf 'Stack did not become healthy. Inspect: scripts/dev-compose.sh logs --tail=80\n' >&2
exit 1
