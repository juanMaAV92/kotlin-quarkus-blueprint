#!/usr/bin/env bash
# Runs peak.js against the jar in a 1 CPU / 1 GB container with a pool of 20. See README.md.
# Needs Docker. Extra Gradle arguments are passed through, e.g. ./scripts/load/peak.sh -PuseMavenLocal
set -euo pipefail
cd "$(dirname "$0")/../.."

# The 50 ms endpoint is compiled into a throwaway copy of the project: the repository's own
# src/ and build/ are never touched.
work=$(mktemp -d)
# Names of this run only: the cleanup must never reach the containers of another one, not even of
# another machine on the same daemon. mktemp gives the random part.
run="sdd-load-$(basename "$work" | tr -cd 'A-Za-z0-9')-$RANDOM"
cleanup() {
  docker rm -f "$run-k6" "$run-app" "$run-pg" >/dev/null 2>&1 || true
  docker network rm "$run-net" >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

tar --exclude ./build --exclude ./.gradle --exclude ./.git -cf - . | tar -xf - -C "$work"
cp scripts/load/SlowQueryResource.kt "$work/src/main/kotlin/com/juanmaav/blueprint/infra/persistence/"
(cd "$work" && ./gradlew quarkusBuild -q --project-cache-dir "$work/.gradle" "$@")
app="$work/build/quarkus-app"

docker network create "$run-net" >/dev/null
# Hosts go by alias: with the name of the service in front, a container name may exceed the 63 characters of a DNS label.
docker run -d --name "$run-pg" --network "$run-net" --network-alias pg -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=blueprint postgres:16 >/dev/null
until docker exec "$run-pg" pg_isready -q -U postgres; do sleep 0.5; done

docker run -d --name "$run-app" --network "$run-net" --network-alias app --cpus 1 --memory 1g -v "$app":/deployments:ro \
  -e DB_HOST=pg -e DB_NAME=blueprint -e DB_USER=postgres -e DB_PASSWORD=postgres \
  -e DB_POOL_MAX_SIZE="${DB_POOL_MAX_SIZE:-20}" -e JOBS_ENABLED=false -e QUARKUS_OTEL_SDK_DISABLED=true \
  eclipse-temurin:25-jre-alpine \
  java -XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError -jar /deployments/quarkus-run.jar >/dev/null
# k6 runs in the same Docker network: through a published port, the host's proxy resets part of
# the 2,800 connections that open at once, and that would be measured as errors of the service.
k6() { docker run --rm -i --name "$run-k6" --network "$run-net" -v "$PWD/scripts/load":/load:ro grafana/k6 run -q "$@"; }
app_curl() { docker exec "$run-app" wget -q -O - "$@"; }

until app_curl localhost:8080/health/ready >/dev/null 2>&1; do sleep 0.5; done

id=$(app_curl --header 'Content-Type: application/json' \
  --post-data '{"name":"Load","email":"load@test.com","age":30}' localhost:8080/users | sed -E 's/.*"id":"([^"]+)".*/\1/')

failed=0
measure() {
  echo "== $1"
  k6 -e URL="http://app:8080$2" /load/peak.js || failed=1
  echo "500s in the log: $(docker logs $run-app 2>&1 | grep -c 'Unexpected error' || true)"
}
# Warm up the JIT first: a cold JVM on one CPU would be measuring compilation.
k6 --vus 50 --duration 10s -e URL="http://app:8080/users/$id" - >/dev/null <<'JS'
import http from 'k6/http';
export default () => { http.get(__ENV.URL); };
JS
measure "GET /users/{id}" "/users/$id"
measure "50 ms query" "/load/slow"
exit "$failed"
