#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/common.sh"
# Run inside the broker: its advertised loopback address is reachable here and on the host.
topic="MarketplaceSmoke$(date +%s)"
body="marketplace-smoke-$topic"
compose exec -T -e JAVA_OPT_EXT='-Xms64m -Xmx128m' rocketmq-broker sh mqadmin updateTopic \
  -n rocketmq-namesrv:9876 -b 127.0.0.1:10911 -t "$topic" -r 1 -w 1
sent="$(compose exec -T -e JAVA_OPT_EXT='-Xms64m -Xmx128m' rocketmq-broker sh mqadmin sendMessage \
  -n rocketmq-namesrv:9876 -t "$topic" -p "$body")"
printf '%s\n' "$sent"
[[ "$sent" == *SEND_OK* ]]
received="$(compose exec -T -e JAVA_OPT_EXT='-Xms64m -Xmx128m' rocketmq-broker sh mqadmin consumeMessage \
  -n rocketmq-namesrv:9876 -t "$topic" -b marketplace-broker -i 0 -o 0 -c 1)"
printf '%s\n' "$received"
[[ "$received" == *"$body"* ]]
echo 'PASS: RocketMQ sent and consumed one message'
