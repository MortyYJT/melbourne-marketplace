# M5-02 review checks

The rework bounds Gateway's retained Redis commands, contains Sentinel diagnostic
files, and makes the edge subnet mandatory. Rates, fail-open admission, denylist
fail-closed behaviour and authority outcomes are unchanged. No dependency version,
container count or JVM/container memory cap changes.

## Hung Redis

`GatewayRedisQueueTests` uses the production limiter factory and bucket against
Redis 7.4. It warms the script/connection, pauses the container (TCP stays open),
then sends 2,048 distinct bucket calls with 512 in flight and the production 200 ms
deadline/fail-open result. An unpause in `finally` allows cleanup even on failure.

Before the fix both tests failed: the default limit was 2,147,483,647 and there were
no driver queue rejections. After `requestQueueSize(256)` and
`disconnectedBehavior(REJECT_COMMANDS)` on **both** Gateway factories, the run printed:

```text
PAUSED REDIS: admissions=2048 failOpen=2048 queueRejections=1792
Tests run: 2, Failures: 0, Errors: 0, Skipped: 0
```

Excess commands were rejected by Lettuce rather than accumulating. This tests the bounded driver queue and
fail-open results, not a fragile heap-size threshold or an entire-site load claim.
The companion assertion checks both factories' queue/disconnect options. Existing
authentication tests continue to prove denylist errors reject authentication.
A subscriber timeout alone does not remove a command awaiting a Redis reply.

```sh
JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home" ./mvnw -B -pl marketplace-gateway -am \
  -Dtest=GatewayRedisQueueTests -Dsurefire.failIfNoSpecifiedTests=false test
```

## Sentinel 1.8.9 logs

A fresh, core-only JVM loads a QPS-zero rule, records 100 blocked calls, and waits
3.2 seconds. The source is
[SentinelLoggingProbe](../../marketplace-gateway/src/test/java/com/melbournemarketplace/gateway/SentinelLoggingProbe.java).
It ran locally in `eclipse-temurin:21-jre` (image ID
`sha256:6e0dd5f345b2782e52b797ba7dd757791c456c8acdbdbe4b59054a22206f5811`),
as UID/GID 10001 with a 384 MiB container cap. This checks startup/blocking log
behaviour, not application throughput. No shared-server access.

With only `csp.sentinel.metric.flush.interval=0`, there were no metric files but
record/block/EagleEye files remained. With the deployed options, record output went
to the console and the remaining files stayed under the disposable tmpfs:

| Probe | Record file | Block file | EagleEye self file | Home overlay log directory |
| --- | ---: | ---: | ---: | --- |
| Flush disabled only | 5,769 B | 67 B | 142 B | present |
| Deployed logging flags | absent (console) | 67 B | 142 B | absent |

The second run's `df -k` showed a **1,024 KiB** tmpfs, **8 KiB used**, mounted at
`/run/sentinel`. All 100 calls were blocked in both runs. Full output is preserved
in [results/m5-02-review](results/m5-02-review/).

The deployed Gateway/Listing/Trade options are:

```text
-Dcsp.sentinel.metric.flush.interval=0
-Dcsp.sentinel.log.output.type=console
-Dcsp.sentinel.log.dir=/run/sentinel
-DJM.LOG.PATH=/run/sentinel
```

Each service mounts `/run/sentinel:rw,noexec,nosuid,size=1m,uid=10001,mode=0700` (the image user is uid 10001, gid 999; the probe below used gid 10001, review re-ran it as 10001:999).
`JM.LOG.PATH` also contains EagleEye's self log; changing only Sentinel's log directory
would leave that file outside the bound. Diagnostic files may be lost when the tmpfs
fills or on restart; Micrometer counters are independent and remain the operational
source. The tmpfs uses the existing container memory allowance.

To reproduce after `./mvnw -B -pl marketplace-gateway -am -DskipTests test-compile`:

```sh
probe_classes="$PWD/marketplace-gateway/target/test-classes"
probe_core="$HOME/.m2/repository/com/alibaba/csp/sentinel-core/1.8.9/sentinel-core-1.8.9.jar"
docker run --rm --memory=384m --user 10001:10001 \
  --tmpfs /run/sentinel:rw,noexec,nosuid,size=1m,uid=10001,gid=10001,mode=0700 \
  -v "$probe_classes:/probe:ro" -v "$probe_core:/sentinel.jar:ro" \
  -e JAVA_TOOL_OPTIONS='-Xmx160m -Dcsp.sentinel.metric.flush.interval=0 -Dcsp.sentinel.log.output.type=console -Dcsp.sentinel.log.dir=/run/sentinel -DJM.LOG.PATH=/run/sentinel -Duser.home=/tmp/probe-home' \
  --entrypoint sh eclipse-temurin:21-jre -c \
  'java -cp /probe:/sentinel.jar com.melbournemarketplace.gateway.SentinelLoggingProbe; df -k /run/sentinel; find /run/sentinel -type f -printf "%P %s bytes\n"; test ! -d /tmp/probe-home/logs'
```

Omit the tmpfs and the three log-routing properties to reproduce flush-only file
output under `/tmp/probe-home/logs` in the disposable container.

## Edge subnet

Compose now requires `${EDGE_CIDR:?Set EDGE_CIDR}`. `deploy.sh` validates the first
inspected subnet as an IPv4 CIDR (four octets 0–255, prefix 0–32) before calling
Compose. The guard explicitly returns failure even in the rollback `set +e` path.
There is no IPv6 selection logic: lead confirmed the deployed edge network is IPv4.
Deploy tests reject empty/IPv6/out-of-range input, check the exported CIDR on actual
Compose invocations in the fixture, and verify missing input fails Compose rendering.
