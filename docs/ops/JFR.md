# Record a local Java 21 service with JFR

Use the local demo, not the shared live host. The runtime JRE supports startup
recordings without installing an agent or attach tooling in the application.

```sh
mkdir -p scripts/target/jfr
```

Create ignored `scripts/target/jfr-override.json` containing:

```json
{"services":{"trade":{"environment":{"JAVA_TOOL_OPTIONS":"-Xmx160m -XX:+UseSerialGC -XX:MaxMetaspaceSize=128m -XX:MaxDirectMemorySize=32m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:StartFlightRecording=name=trade,settings=profile,duration=120s,filename=/tmp/trade.jfr"}}}}
```

```sh
docker compose -p marketplace-dev -f scripts/target/compose.json \
  -f scripts/target/jfr-override.json up -d --no-deps trade
# Wait for /api/v1/health to report UP, then:
scripts/e2e.sh
# Wait for the 120-second recording duration, then:
container=$(scripts/dev-compose.sh ps -q trade)
docker cp "$container:/tmp/trade.jfr" scripts/target/jfr/trade.jfr
scripts/dev-compose.sh up -d --no-deps trade # removes the temporary startup option
```

Read with JDK21's tools, or open the recording in JDK Mission Control:

```sh
"$JAVA_HOME/bin/jfr" summary scripts/target/jfr/trade.jfr
"$JAVA_HOME/bin/jfr" print --events jdk.CPULoad,jdk.GCPhasePause,jdk.JavaMonitorEnter,jdk.SocketRead,jdk.ThreadPark scripts/target/jfr/trade.jfr
```

Compare allocation, CPU samples,
GC pauses, blocked threads/socket latency and Hikari wait metrics during the same
load window. Relate the time window to trace/correlation IDs in structured logs;
JFR does not automatically contain every OpenTelemetry span. Record the environment,
load and timing before drawing conclusions. Recordings can contain application
strings: keep them local/ignored and inspect before sharing. No agent or extra
long-running process is installed in the application. Do not change server caps
or enable continuous profiling as part of this recipe.
