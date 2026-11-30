# Server-lite demo

This deployment serves the static landing page and four infrastructure-free Java skeletons: gateway, user, listing and trade. Search and all business features remain planned. Database, Redis, Nacos and messaging are deliberately absent at this stage. The page displays target architecture separately from current service health.

## Ship prebuilt JARs from the local checkout

The server does not need Git, Maven, a JDK or access to this private repository.
Build portable executable JARs locally, transfer `deploy/` and `web/`, and build
small runtime images on the Ubuntu linux/amd64 server using its native
`eclipse-temurin:21-jre` image. Docker selects arm64 on Apple Silicon for local
verification; no Mac-built container image is sent to the server.

Locally, use JDK 21 and run from the tested commit you intend to deploy. Tests are
run by the merge gate; shipping deliberately uses `-DskipTests` to avoid repeating
them. The packaging-only command is safe to run without a host or credentials:

```sh
export JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home"
deploy/ship.sh --prepare-only
# Four executable JARs now exist at deploy/jars/marketplace-{gateway,user,listing,trade}.jar.
```

`deploy/jars/` is ignored by Git. The runtime Dockerfile copies only the selected
JAR and contains no Maven stage. Its module names and artifact version match the
current Maven project; update the copy filenames in `ship.sh` when that version
changes.

For a real deployment, set environment variables; no host or key is stored in the
repository:

```sh
DEPLOY_HOST=ubuntu@<ip> \
DEPLOY_SSH_OPTS="-i ~/.ssh/<key> -o IdentitiesOnly=yes" \
EDGE_NETWORK=deploy_default deploy/ship.sh
```

`DEPLOY_DIR` defaults to `~/marketplace` **on the server**. Set it to another remote
path if needed. SSH options are whitespace-separated flags, not a shell program;
use a key path without spaces or an SSH config host alias for more complex setup.
The remote network must be the existing Caddy Docker network; `deploy_default`
in the example must match the actual server configuration.

The script runs `./mvnw -B -q -DskipTests package`, copies four Boot JARs, then uses
**one** `rsync -az --delete` transfer to keep `deploy/` and `web/` as siblings in the
remote directory. Deletion applies inside these two directories: do not keep
server-only files or rollback backups there. Local design screenshots and Python
bytecode are excluded. It waits 30 seconds after rsync before its single explicit
SSH call, because this server drops connections opened closer together. Avoid
opening another SSH connection during that interval.

The SSH command exports `IMAGE_TAG` (the local Git short SHA, 12 characters) and
`EDGE_NETWORK`, then runs `deploy/deploy.sh`. The server needs Docker Engine with
Compose v2, rsync, a POSIX shell and `free`; no remote Git checkout is involved.
The transferred files must remain present for nginx's read-only bind mounts.

## Server runtime deployment

`deploy/deploy.sh` requires the supplied `IMAGE_TAG` and `EDGE_NETWORK`. It prints
`free -h` before/after, builds runtime-only images with the supplied tag, recreates
the stack (including nginx so bind-mounted configuration is loaded), waits for
all three downstream health probes to report UP through nginx and prints
`docker stats --no-stream`. It neither pulls Git nor changes Caddy or DNS. A failed
health wait leaves the containers available for diagnosis and exits nonzero.

The aggregate container memory limit is **1,056 MiB**: four JVMs at 256 MiB plus
nginx at 32 MiB, under ADR-009's 1.2 GiB budget. Docker and image-build overhead are
additional. JVM defaults remain `-Xmx160m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m`;
check actual memory because native buffers, threads and code cache also consume
space. The server's runtime build does not start Maven or run tests.

## Full source Docker builds (local / CI alternative)

The root multi-stage Dockerfile is retained for environments that should compile
source inside Docker. It runs Maven and tests before copying the executable JAR
into a Temurin JRE image. This is **not** the server-lite Compose build path:

```sh
docker build --build-arg MODULE=marketplace-gateway -t marketplace/gateway:source .
# Optional if Maven Central is unreachable:
docker build --build-arg MODULE=marketplace-gateway \
  --build-arg MAVEN_MIRROR_URL=https://maven.aliyun.com/repository/central \
  -t marketplace/gateway:source .
```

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

## Rollback without server Git access

Keep previous commit-tagged JVM images; do not prune them during shipping. Before
a new transfer, record the current image tag (for example with `docker ps --format
'{{.Names}} {{.Image}}'`) and preserve the current `deploy/` and `web/` outside those
directories. From an already-open server session, a bundle can be kept under
`releases/` in the deployment root:

```sh
mkdir -p releases
tar -czf releases/<previous-image-tag>.tar.gz deploy web
```

Respect the same 30-second connection spacing if opening a session to do this.
The shipping transfer targets only `deploy/` and `web/`, so sibling `releases/`
is preserved. To restore the previous runtime configuration and static files,
run on the server from that deployment root:

```sh
export EDGE_NETWORK=<existing-caddy-network>
docker compose -f deploy/compose.server-lite.yaml down
tar -xzf releases/<previous-image-tag>.tar.gz
export IMAGE_TAG=<previous-12-character-image-tag>
docker compose -f deploy/compose.server-lite.yaml up -d --force-recreate --no-build --pull never
docker compose -f deploy/compose.server-lite.yaml exec -T web wget -qO- http://localhost/api/v1/health
```

There is no `git checkout` on the server. If a prior JVM image is missing, rebuild
it from the restored JAR bundle with the prior `IMAGE_TAG`. nginx uses
`nginx:alpine`, so record its image ID too if exact nginx rollback is required.
`down` preserves the external edge network and does not touch other projects.

## Local verification

Docker Desktop can build the same runtime path using the locally prepared JARs:

```sh
deploy/ship.sh --prepare-only
python3 -m unittest discover -s deploy/tests -v
sh -n deploy/ship.sh deploy/deploy.sh
docker network create marketplace-edge-test
export EDGE_NETWORK=marketplace-edge-test
export IMAGE_TAG=$(git rev-parse --short=12 HEAD)
docker compose -f deploy/compose.server-lite.yaml build
docker compose -f deploy/compose.server-lite.yaml up -d
docker compose -f deploy/compose.server-lite.yaml exec -T web wget -qO- http://localhost/api/v1/health
docker compose -f deploy/compose.server-lite.yaml exec -T web wget -qO- http://localhost/
docker stats --no-stream $(docker compose -f deploy/compose.server-lite.yaml ps -q)
docker compose -f deploy/compose.server-lite.yaml down
docker network rm marketplace-edge-test
```

Shipping contract tests substitute local stubs for rsync, SSH and sleep; they make
no network connections. They check preparation, transfer ordering, the 30-second
pause, one explicit SSH call, remote paths and revision/network forwarding.

The stack intentionally publishes no ports. A temporary local-only Compose
override can publish nginx on a free localhost port for browser inspection; do
not use that override on the server.
