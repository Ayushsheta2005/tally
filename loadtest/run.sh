#!/usr/bin/env bash
# Runs every load scenario against a fresh database and checks correctness afterwards.
#   ./loadtest/run.sh                 all scenarios
#   ./loadtest/run.sh steady mixed    only these
# Needs: Postgres from scripts/dev-up.sh, k6, the built jars (make build), python3.
set -euo pipefail
cd "$(dirname "$0")/.."

export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}
JAVA="$JAVA_HOME/bin/java"
PG="psql -h 127.0.0.1 -p 55440 -U postgres -v ON_ERROR_STOP=1 -qAt"
DB=tally_load
OUT=loadtest/out
SIM_LATENCY_MS=${SIM_LATENCY_MS:-20}   # a card network round trip is never free
mkdir -p "$OUT"
SCENARIOS=${*:-"steady retry_storm mixed webhooks hot_naive hot_split"}

APP_PID=""; SIM_PID=""; RX_PID=""
cleanup() {
  for p in $APP_PID $SIM_PID $RX_PID; do kill "$p" 2>/dev/null || true; done
  wait 2>/dev/null || true
}
trap cleanup EXIT

start_stack() {  # $1 = extra app args
  cleanup; APP_PID=""; SIM_PID=""; RX_PID=""
  $PG -d postgres -c "drop database if exists $DB with (force)" -c "create database $DB"
  "$JAVA" -cp "processor-sim/build/install/processor-sim/lib/*" tally.sim.ProcessorSim 4242 7 > "$OUT/sim.log" 2>&1 &
  SIM_PID=$!
  python3 loadtest/receiver.py 9099 > /dev/null 2>&1 &
  RX_PID=$!
  "$JAVA" -Xms1g -Xmx1g -jar app/build/libs/tally.jar \
    --spring.datasource.url=jdbc:postgresql://127.0.0.1:55440/$DB \
    --tally.availability-delay=0s --tally.payout-delay=2s --tally.reconcile-after=3s \
    --tally.processor-timeout=2s --tally.webhook-backoff-base=1s --tally.webhook-backoff-cap=10s \
    --tally.webhook-allow-private-hosts=true --logging.level.root=WARN $1 > "$OUT/app.log" 2>&1 &
  APP_PID=$!
  for _ in $(seq 1 120); do curl -sf localhost:8080/actuator/health > /dev/null && break; sleep 0.25; done
  curl -sf -XPOST localhost:4242/admin/faults -d "{\"latency_ms\": $SIM_LATENCY_MS}" > /dev/null
}

quiesce() {  # wait until nothing is in flight: attempts settled, webhooks drained
  for _ in $(seq 1 240); do
    local n
    n=$($PG -d $DB -c "select (select count(*) from processor_attempts where status='pending')
                             + (select count(*) from deliveries where status='pending' and attempts = 0)")
    [ "$n" = "0" ] && return 0
    sleep 0.5
  done
  echo "WARNING: still in flight after 2 minutes" >&2
}

checks() {  # $1 = scenario
  local s=$1
  quiesce
  local verify
  verify=$("$JAVA" -jar app/build/libs/tally.jar verify-ledger \
    --spring.datasource.url=jdbc:postgresql://127.0.0.1:55440/$DB --logging.level.root=ERROR 2>/dev/null | grep -E "ledger OK|PROBLEM" | head -5 | tr "\n" " ")
  local stats; stats=$(curl -s localhost:4242/admin/stats)
  local sim_cap; sim_cap=$(echo "$stats" | python3 -c 'import sys,json;print(json.load(sys.stdin).get("captured_usd",0))')
  local db_cap; db_cap=$($PG -d $DB -c "select coalesce(sum(amount_captured),0) from payment_intents where currency='usd'")
  local sim_ref; sim_ref=$(echo "$stats" | python3 -c 'import sys,json;print(json.load(sys.stdin).get("refunded_usd",0))')
  local db_ref; db_ref=$($PG -d $DB -c "select coalesce(sum(amount),0) from refunds where status='succeeded' and currency='usd'")
  local pis; pis=$($PG -d $DB -c "select count(*) from payment_intents")
  local keys; keys=$($PG -d $DB -c "select count(*) from idempotency_keys where request_path='/v1/payment_intents' and key not like 'auto_%'")
  local lag; lag=$($PG -d $DB -c "select coalesce(round(percentile_cont(0.5) within group (order by extract(epoch from d.delivered_at - e.created_at))::numeric * 1000), 0)
      || ' / ' || coalesce(round(percentile_cont(0.99) within group (order by extract(epoch from d.delivered_at - e.created_at))::numeric * 1000), 0)
      || ' ms (' || count(*) || ' delivered)'
      from deliveries d join events e on e.id = d.event_id where d.status = 'delivered'")
  {
    echo "### $s"
    echo "- verify-ledger: $verify"
    echo "- processor captured usd: sim=$sim_cap tally=$db_cap $([ "$sim_cap" = "$db_cap" ] && echo MATCH || echo MISMATCH)"
    echo "- processor refunded usd: sim=$sim_ref tally=$db_ref $([ "$sim_ref" = "$db_ref" ] && echo MATCH || echo MISMATCH)"
    echo "- payment intents: $pis; distinct client keys on create: $keys"
    echo "- webhook delivery lag p50 / p99: $lag"
    echo
  } | tee -a "$OUT/checks.md"
}

k6run() {  # $1 = script, $2 = name, rest = k6 env flags
  local script=$1 name=$2; shift 2
  # a crossed threshold is a result to report, not a reason to stop the other scenarios
  k6 run --quiet --summary-export "$OUT/$name.json" "$@" "loadtest/$script.js" 2>&1 | tail -40 | tee "$OUT/$name.txt" || true
}

: > "$OUT/checks.md"
for s in $SCENARIOS; do
  echo "================ $s"
  case $s in
    steady)      start_stack ""; k6run steady steady -e RATE=${RATE:-300} -e DURATION=60s ;;
    retry_storm) start_stack ""; k6run retry_storm retry_storm -e RATE=100 -e DURATION=45s ;;
    mixed)       start_stack ""; k6run mixed mixed -e RATE=${RATE:-300} -e DURATION=60s ;;
    webhooks)    start_stack ""; k6run steady webhooks -e RATE=200 -e DURATION=30s -e WEBHOOK_URL=http://127.0.0.1:9099/hook ;;
    hot_naive)   start_stack "--tally.lock-platform-accounts=true"; k6run capacity hot_naive -e VUS=64 -e DURATION=30s ;;
    hot_split)   start_stack "--tally.lock-platform-accounts=false"; k6run capacity hot_split -e VUS=64 -e DURATION=30s ;;
    *) echo "unknown scenario $s"; exit 1 ;;
  esac
  checks "$s"
done
echo "results in $OUT/"
