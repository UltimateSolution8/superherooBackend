#!/usr/bin/env bash
set -euo pipefail

test_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
backend=$(cd "$test_dir/../../.." && pwd)
realtime=$(cd "$backend/../Realtime" && pwd)
fixture=superherooo-readiness
run_dir=$(mktemp -d "${TMPDIR:-/tmp}/superherooo-readiness.XXXXXX")
node_bin=$(command -v node)
java_bin="${JAVA_HOME:?Set JAVA_HOME to JDK 21}/bin/java"
test -d "$realtime/node_modules/socket.io-client" || { echo 'Run npm ci in Realtime first.' >&2; exit 1; }
test -f "$backend/target/api-0.1.0.jar" || { echo 'Build the API with mvn package first.' >&2; exit 1; }
for port in 18081 18090; do
  if curl -s --max-time 1 -o /dev/null "http://127.0.0.1:$port/health"; then
    echo "Local test port $port is already occupied." >&2
    exit 1
  fi
done

admin_password=$(openssl rand -hex 24)
access_secret=$(openssl rand -hex 32)
refresh_secret=$(openssl rand -hex 32)
internal_secret=$(openssl rand -hex 32)
bank_key=$(openssl rand -base64 32)
booking_rate=20
if [[ ${READINESS_LOAD:-0} == 1 ]]; then
  booking_rate=240
  echo 'Local capacity profile: booking rate limit 240/min for the single loopback load generator (production defaults unchanged).'
fi
online_payments=false
gateway_env=()
if [[ ${READINESS_RAZORPAY_TEST:-0} == 1 ]]; then
  if [[ ${RAZORPAY_KEY_ID:-} != rzp_test_* || -z ${RAZORPAY_KEY_SECRET:-} ]]; then
    echo 'Refusing checkout smoke test without a Razorpay test key.' >&2
    exit 1
  fi
  online_payments=true
  gateway_env=("RAZORPAY_KEY_ID=$RAZORPAY_KEY_ID" "RAZORPAY_KEY_SECRET=$RAZORPAY_KEY_SECRET")
fi
api_pid=''
gateway_pid=''
cleanup() {
  if [[ -n "$api_pid" ]]; then kill "$api_pid" 2>/dev/null || true; fi
  if [[ -n "$gateway_pid" ]]; then kill "$gateway_pid" 2>/dev/null || true; fi
  printf 'Synthetic service logs: %s\n' "$run_dir"
}
trap cleanup EXIT

docker compose -p "$fixture" -f "$test_dir/readiness-compose.yml" up -d --wait
env -i HOST=127.0.0.1 PORT=18090 REDIS_URL=redis://127.0.0.1:56379 \
  JWT_ACCESS_SECRET="$access_secret" REALTIME_INTERNAL_SECRET="$internal_secret" \
  "$node_bin" "$realtime/index.js" >"$run_dir/realtime.log" 2>&1 &
gateway_pid=$!

cd "$backend"
env -i SERVER_ADDRESS=127.0.0.1 PORT=18081 APP_ENV=dev \
  SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:54329/superherooo_readiness \
  DATABASE_USER=readiness DATABASE_PASSWORD=readiness-local-only DATABASE_SSL=false DATABASE_SSLMODE=disable \
  REDIS_URL=redis://127.0.0.1:56379 RABBITMQ_HOST=127.0.0.1 RABBITMQ_PORT=55672 \
  RABBITMQ_USERNAME=readiness RABBITMQ_PASSWORD=readiness-local-only \
  JWT_ACCESS_SECRET="$access_secret" JWT_REFRESH_SECRET="$refresh_secret" \
  REALTIME_HTTP_PUBLISH_URL=http://127.0.0.1:18090/internal/publish REALTIME_HTTP_PUBLISH_SECRET="$internal_secret" \
  BOOTSTRAP_ADMIN_EMAIL=readiness-admin@example.test BOOTSTRAP_ADMIN_PASSWORD="$admin_password" BOOTSTRAP_ADMIN_PHONE=9000888811 \
  BANK_ACCOUNT_ENCRYPTION_KEYS="readiness:$bank_key" BANK_ACCOUNT_ACTIVE_KEY_ID=readiness \
  LIVEKIT_URL=ws://127.0.0.1:17880 LIVEKIT_API_KEY=synthetic LIVEKIT_API_SECRET="$internal_secret" \
  PAYMENTS_ONLINE_ENABLED="$online_payments" PAYOUTS_ENABLED=false TASK_SEARCH_TIMEOUT_SECONDS=60 MATCH_HELPER_STALE_AFTER_SECONDS=30 \
  RATE_LIMIT_TASK_CREATE_PER_MIN="$booking_rate" TASK_CREATE_MONITOR_ENABLED=false \
  ${gateway_env[@]+"${gateway_env[@]}"} \
  "$java_bin" -Xmx768m -jar target/api-0.1.0.jar >"$run_dir/api.log" 2>&1 &
api_pid=$!

for _ in $(seq 1 60); do
  kill -0 "$api_pid" 2>/dev/null || { echo 'Test API exited before startup.' >&2; exit 1; }
  if rg -q 'Bootstrapped admin|Updated bootstrapped admin' "$run_dir/api.log" && \
    curl -fsS --max-time 1 -o /dev/null http://127.0.0.1:18081/api/v1/health && \
    curl -fsS --max-time 1 -o /dev/null http://127.0.0.1:18090/health; then
    READINESS_ADMIN_PASSWORD="$admin_password" "$node_bin" "$test_dir/readiness-e2e.cjs"
    exit
  fi
  sleep 1
done
echo 'Timed out waiting for the isolated stack.' >&2
exit 1
