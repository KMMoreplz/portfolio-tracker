#!/usr/bin/env bash
set -eu
for name in tracked-instruments-changed broker-operation-observed broker-import-progress broker-import-conflict broker-import-ack payout-candidate; do
  for topic in "$name.v1" "$name.v1.dlq"; do
    /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --create --if-not-exists \
      --replication-factor 1 --partitions 3 --topic "$topic"
  done
done
