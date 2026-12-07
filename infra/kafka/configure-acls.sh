#!/usr/bin/env bash
# Provision E4 permissions on a dedicated, preconfigured Kafka cluster.
set -euo pipefail

usage() {
  printf 'Usage: %s --plan|--apply BOOTSTRAP ADMIN_CLIENT_CONFIG PORTFOLIO MARKET BROKER TELEGRAM
' "$0" >&2
  exit 2
}
[[ $# == 7 ]] || usage
mode=$1
bootstrap=$2
config=$3
portfolio=$4
market=$5
broker=$6
telegram=$7
[[ $mode == --plan || $mode == --apply ]] || usage
[[ -n $bootstrap && -n $config ]] || usage
declare -A distinct=()
for principal in "$portfolio" "$market" "$broker" "$telegram"; do
  [[ $principal =~ ^User:[A-Za-z0-9._-]+$ && $principal != User:ANONYMOUS && -z ${distinct[$principal]:-} ]] || usage
  distinct[$principal]=1
done
[[ $mode == --plan || -r $config ]] || usage

acl() {
  if [[ $mode == --plan ]]; then
    printf '%s\n' "$*"
  else
    "${KAFKA_ACLS_BIN:-kafka-acls.sh}" --bootstrap-server "$bootstrap" --command-config "$config" \
      --add --resource-pattern-type literal "$@"
  fi
}
producer() {
  local principal=$1 topic
  shift
  acl --allow-principal "$principal" --cluster --operation IdempotentWrite
  for topic in "$@"; do
    acl --allow-principal "$principal" --topic "$topic" --operation Write --operation Describe
  done
}
consumer() {
  local principal=$1 group=$2 topic
  shift 2
  acl --allow-principal "$principal" --group "$group" --operation Read
  for topic in "$@"; do
    acl --allow-principal "$principal" --topic "$topic" --operation Read --operation Describe
  done
}

producer "$portfolio" tracked-instruments-changed.v1 broker-import-ack.v1 payout-candidate.v1 \
  broker-operation-observed.v1.dlq broker-import-progress.v1.dlq broker-import-conflict.v1.dlq
consumer "$portfolio" portfolio-import-v1 broker-operation-observed.v1 broker-import-progress.v1 broker-import-conflict.v1
producer "$market" tracked-instruments-changed.v1.dlq
consumer "$market" market-tracking-v1 tracked-instruments-changed.v1
producer "$broker" broker-operation-observed.v1 broker-import-progress.v1 broker-import-conflict.v1 broker-import-ack.v1.dlq
consumer "$broker" broker-sync-ack-v1 broker-import-ack.v1
producer "$telegram" payout-candidate.v1.dlq
consumer "$telegram" telegram-payout-v1 payout-candidate.v1
