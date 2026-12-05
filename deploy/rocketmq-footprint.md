# RocketMQ server-lite candidate (M3-04)

Historical measurement from M3-04. D-05 now activates this setup without a
profile gate; see README.md for the current activation procedure. The measured
setup has no Proxy/Controller, host ports or edge network;
NameServer and broker use only the internal backend network. Broker storage is a
persistent named volume. Create the three contract topics before enabling workers.

## Measurement

Measured locally on Docker Desktop Linux/arm64 with `apache/rocketmq:5.3.2`.
The same JVM flags and broker config as Compose were used, with loopback ports
9876/10911/10909 added only for the local probe and brokerIP1=127.0.0.1 for
remoting's advertised address. Production uses the broker's internal address.
Samples from `docker stats --no-stream` (MiB); process RSS from the Java
process's `/proc/<pid>/status` VmRSS (KiB):

| Sample | NameServer Docker / RSS | Broker Docker / RSS | Docker total |
|---|---:|---:|---:|
| Idle after startup | 112.8 MiB / 115688 KiB | 259.7 MiB / 281916 KiB | 372.5 MiB |
| Light load / immediately afterwards | 124.2 MiB / 123812 KiB | 222.3 MiB / 264488 KiB | 346.5 MiB |

Light load: a remoting producer sent 100 ordinary and 10 exact-timestamp delayed
messages, each 1 KiB, at approximately 20 sends/second. A remoting push consumer
received all 110; output: `MEASURE PASS: 100 ordinary + 10 timestamp-delayed 1KiB
messages sent and consumed`. Lower post-load broker usage reflects GC/reclaim;
these are samples, not peak guarantees. Docker accounting excludes reclaimable
inactive file cache; process RSS is a different metric and includes shared/mapped pages.

The timer wheel failed startup with `OutOfMemoryError: Direct buffer memory` at
32 MiB direct memory; 64 MiB works. Heap maxima are 48 MiB (NameServer) and
128 MiB (broker). Commitlog and timer-log files are 16 MiB, consume-queue files
300000 bytes. The image's CMS/G1 defaults are explicitly disabled before selecting
Serial GC. NameServer approached its initial 128 MiB cap, so the proposed cap is
160 MiB; broker cap is 384 MiB. **Total caps: 544 MiB**, under the requested
approximately 600 MiB budget. No OOM kill occurred in the successful probe.

This looks feasible for a light-load deployment, not established safe on the shared
amd64 server. Its existing caps plus this candidate total 2288 MiB; available host
memory, page cache and transient startup/admin-tool JVMs still need observation.
Repeat on amd64 and watch cgroup memory/events under realistic load before shipping.
`mqadmin` itself starts another JVM: run administrative clients separately or budget
for that transient memory. D-05 budgets a short-lived admin JVM and now includes
MQ startup/topic provisioning in deploy.sh; the measurements above are unchanged.
