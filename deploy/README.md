# Server-lite demo

This deployment serves the static landing page and four infrastructure-free Java skeletons: gateway, user, listing and trade. Search and all business features remain planned. Database, Redis, Nacos and messaging are deliberately absent at this stage. The page displays target architecture separately from current service health.

## Before deploying

Run these commands **on the Ubuntu linux/amd64 server**, from a clone of this repository. Images are built there, using the server's native architecture; no Mac-built image is shipped to the server. The official Maven/JDK and Temurin JRE base images support both amd64 and arm64.

Docker Engine with Compose v2, Git, an existing Caddy container and its shared external Docker network are required. Find Caddy's actual network with `docker inspect <caddy-container>`; do not guess or recreate it. The clone and `deploy/nginx.conf` must remain present because nginx uses read-only bind mounts.

The aggregate memory limit is **1,056 MiB**: four JVM containers at 256 MiB plus nginx at 32 MiB. This is under ADR-009's 1.2 GiB container limit budget; Docker and build memory are additional. The JVM defaults are `-Xmx160m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m`. Heap and metaspace are maxima, not a guarantee that native overhead fits: inspect actual memory after deployment. Avoid parallel builds on the shared 2-vCPU server:

```sh
export COMPOSE_PARALLEL_LIMIT=1
export EDGE_NETWORK=<existing-caddy-network>
# Record the currently deployed IMAGE_TAG before replacing the stack.
docker compose -f deploy/compose.server-lite.yaml images
./deploy/deploy.sh
```

The script prints `free -h` before/after, pulls with `git pull --ff-only`, tags images with the checked-out commit, builds with tests, recreates the stack (including nginx so updated bind-mounted configuration is loaded) and waits for all three downstream health probes to report UP through nginx. It prints `docker stats --no-stream` on success. A failed wait leaves containers available for diagnosis and exits nonzero. It never changes Caddy or DNS.

For networks that cannot reach Maven Central, optionally export `MAVEN_MIRROR_URL=https://maven.aliyun.com/repository/central` before building. The repository and normal builds do not require a mirror.

## Ingress

Only nginx joins both the private internal backend network and `EDGE_NETWORK`, using the alias `marketplace-web`. No container publishes host ports. The gateway and business services join only the private network. Public requests flow Caddy → nginx → gateway; nginx serves the landing page and proxies `/api/` without stripping the path.

Set the DNS A record for `market.mortyyjt.site` to the server. Back up the existing Caddyfile, then add this block to the existing Caddy configuration:

```caddyfile
market.mortyyjt.site {
    encode gzip
    reverse_proxy marketplace-web:80
}
```

Validate the edited file with `caddy validate --config <Caddyfile-path>` in the existing Caddy environment, then gracefully apply it with `caddy reload --config <Caddyfile-path>`. Verify both the existing sites and the new domain. To roll back ingress, restore the Caddyfile backup, validate and reload again. Do not replace or restart the shared proxy.

```sh
curl --fail https://market.mortyyjt.site/
curl --fail https://market.mortyyjt.site/api/v1/health
```

## Health semantics

`GET /api/v1/health` always returns HTTP 200 when the gateway can answer. Its JSON `status` is UP only when user, listing and trade are all UP. Each service is probed concurrently at `/actuator/health`, with a one-second timeout covering connection and body. Errors, non-UP health states and invalid/empty responses become DOWN for that service. This endpoint does not expose internal URLs or exception details.

A JSON DOWN result must be checked even with HTTP 200; `curl --fail` alone is insufficient. The deploy script checks the body. The page marks the gateway unreachable and downstream status unknown if the aggregate endpoint cannot be fetched; it never preserves stale UP readings after a failed refresh. Search is explicitly marked not deployed. This is a reachability check, not a functional marketplace acceptance test.

## Rollback

Keep previous commit-tagged JVM images; do not prune images during deployment. Record both the previous code revision (for the bind-mounted web files/configuration) and image tag. Use a clean checkout, then:

```sh
export EDGE_NETWORK=<existing-caddy-network>
docker compose -f deploy/compose.server-lite.yaml down
# Restore the old web/configuration revision as well as the application images.
git checkout <previous-deployed-commit>
export IMAGE_TAG=<previous-12-character-image-tag>
docker compose -f deploy/compose.server-lite.yaml up -d --force-recreate --no-build --pull never
docker compose -f deploy/compose.server-lite.yaml exec -T web wget -qO- http://localhost/api/v1/health
```

`down` stops only this Compose project, preserves the external edge network and does not touch other applications. nginx uses the upstream `nginx:alpine` image, so record its image ID before deployment if exact nginx rollback is needed. If a previous local image tag is absent, rebuild the previous revision; do not silently start a newer image. Return to your tracked deployment branch before the next `deploy.sh` run.

## Local verification

Docker Desktop runs the same stack on arm64 on Apple Silicon. Create a disposable edge network and run:

```sh
docker network create marketplace-edge-test
export EDGE_NETWORK=marketplace-edge-test
export COMPOSE_PARALLEL_LIMIT=1
docker compose -f deploy/compose.server-lite.yaml build
docker compose -f deploy/compose.server-lite.yaml up -d
docker compose -f deploy/compose.server-lite.yaml exec -T web wget -qO- http://localhost/api/v1/health
docker compose -f deploy/compose.server-lite.yaml exec -T web wget -qO- http://localhost/
docker stats --no-stream $(docker compose -f deploy/compose.server-lite.yaml ps -q)
docker compose -f deploy/compose.server-lite.yaml down
docker network rm marketplace-edge-test
```

The stack intentionally has no published ports. To view it in a host browser locally, add a temporary override outside the repository that publishes only `web` on a free localhost port; do not carry that override to the server. Static content also opens directly from `web/index.html`, but live status requires the nginx/gateway path.
