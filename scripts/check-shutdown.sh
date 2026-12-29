#!/usr/bin/env bash
# Checks the graceful shutdown of the application in a container started as the Dockerfile starts
# it, so that SIGTERM reaches Java the same way: with a request in flight, `docker stop` lets it
# end, refuses new ones, and the container exits with 143. Exits non-zero if a check fails.
# Needs Docker and python3. Extra Gradle arguments are passed through, e.g.
# ./scripts/check-shutdown.sh -PuseMavenLocal
# With IMAGE=<image> it checks that image, already built from the Dockerfile, and builds nothing.
set -euo pipefail
cd "$(dirname "$0")/.."

POSTGRES=postgres:16-alpine
WIREMOCK=wiremock/wiremock:3.9.1
JRE=eclipse-temurin:25-jre-alpine

id="sdd-shutdown-$$-$RANDOM"
work=$(mktemp -d)
network=
# Only what this run created, by the ids Docker gave: a name could be someone else's.
cleanup() {
  local file
  for file in "$work"/*.cid; do
    if [ -s "$file" ]; then docker rm -f -v "$(cat "$file")" >/dev/null 2>&1 || true; fi
  done
  if [ -n "$network" ]; then docker network rm "$network" >/dev/null 2>&1 || true; fi
  rm -rf "$work"
}
trap cleanup EXIT

die() {
  echo "FAIL - $1" >&2
  echo "--- last lines of $id-app" >&2
  docker logs --tail 30 "$id-app" >&2 2>&1 || true
  exit 1
}

check() {
  local name=$1
  shift
  if "$@"; then echo "ok   - $name"; else die "$name"; fi
}

# Retries a command every half second, up to a minute.
wait_for() {
  local what=$1
  shift
  for _ in $(seq 120); do
    if "$@" >/dev/null 2>&1; then return; fi
    sleep 0.5
  done
  die "$what did not happen"
}

# The address on this machine of a container port published on a random one.
address() { docker port "$1" "$2" | head -n 1; }

if [ -n "${IMAGE:-}" ]; then
  application=("$IMAGE")
else
  # Without credentials for GitHub Packages there is no image: the jar is built here, in a copy, and
  # run as the Dockerfile runs it: same base image, directory, environment and entrypoint.
  echo "building the application"
  tar --exclude ./build --exclude ./.gradle --exclude ./.git -cf - . | tar -xf - -C "$work"
  (cd "$work" && ./gradlew quarkusBuild -q --project-cache-dir "$work/.gradle" "$@")

  environment=()
  while IFS= read -r variable; do
    environment+=(-e "$variable")
  done < <(sed -nE 's/^ENV ([A-Z_]+)="?([^"]*)"?$/\1=\2/p' Dockerfile)
  entrypoint=()
  while IFS= read -r -d '' word; do
    entrypoint+=("$word")
  done < <(sed -n 's/^ENTRYPOINT //p' Dockerfile | python3 -I -c 'import json, sys; sys.stdout.write("".join(w + "\0" for w in json.load(sys.stdin)))')
  [ "${#environment[@]}" -gt 0 ] && [ "${#entrypoint[@]}" -gt 1 ] || die "no ENV or ENTRYPOINT read from the Dockerfile"
  application=("${environment[@]}" -v "$work/build/quarkus-app":/deployments:ro -w /deployments
    --entrypoint "${entrypoint[0]}" "$JRE" "${entrypoint[@]:1}")
fi

echo "starting PostgreSQL, the account service and the application"
network=$(docker network create "$id")
# Hosts go by alias: with the name of the service in front, a container name may exceed the 63 characters of a DNS label.
# --cidfile records the id even of a container that was created and failed to start.
docker run -d --cidfile "$work/pg.cid" --name "$id-pg" --network "$id" --network-alias pg -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=blueprint "$POSTGRES" >/dev/null
docker run -d --cidfile "$work/wm.cid" --name "$id-wm" --network "$id" --network-alias wiremock -p 127.0.0.1::8080 "$WIREMOCK" >/dev/null
wiremock="http://$(address "$id-wm" 8080)"
# Over TCP: the server that initialises the database only listens on the socket.
wait_for "PostgreSQL ready" docker exec "$id-pg" pg_isready -q -h 127.0.0.1 -U postgres
wait_for "WireMock ready" curl -sf "$wiremock/__admin/mappings"
# An account service that takes 5 s to answer.
curl -sf -o /dev/null "$wiremock/__admin/mappings" -d '{"request":{"method":"POST","url":"/accounts"},
  "response":{"status":200,"headers":{"Content-Type":"application/json"},"body":"{\"id\":\"account-1\"}","fixedDelayMilliseconds":5000}}'

docker run -d --cidfile "$work/app.cid" --name "$id-app" --network "$id" -p 127.0.0.1::8080 \
  -e DB_HOST=pg -e DB_NAME=blueprint -e DB_USER=postgres -e DB_PASSWORD=postgres \
  -e ACCOUNT_URL="http://wiremock:8080" -e ACCOUNT_READ_TIMEOUT_MS=15000 -e NOTIFICATION_URL=http://localhost:1 \
  "${application[@]}" >/dev/null
app="http://$(address "$id-app" 8080)"
wait_for "the application ready" curl -sf "$app/health/ready"

user=$(curl -sf -H 'Content-Type: application/json' -d '{"name":"Stop","email":"stop@test.com","age":30}' "$app/users" |
  python3 -I -c 'import json, sys; print(json.load(sys.stdin)["id"])')

# The status of a request, its body left in $work/<first argument>. Fails when curl does: no answer.
status() {
  local body=$1
  shift
  curl -s -o "$work/$body" -w '%{http_code}' --max-time 30 "$@"
}
status in-flight.body -X POST "$app/users/$user/account" >"$work/in-flight" &
in_flight=$!
called() { curl -sf "$wiremock/__admin/requests" | grep -q '"url" : "/accounts"'; }
wait_for "the call to the account service" called

started=$(date +%s)
docker stop -t 30 "$id-app" >/dev/null &
stopping=$!
waiting() { docker logs "$id-app" 2>&1 | grep -q 'Waiting for HTTP requests to complete'; }
wait_for "the wait for the requests in flight" waiting

refused=$(status refused.body "$app/users/$user") || die "the request after SIGTERM got no answer"
check "a request that arrives after SIGTERM is refused with 503 (got $refused)" [ "$refused" = 503 ]
wait "$in_flight" || die "the request in flight got no answer"
answered=$(cat "$work/in-flight")
check "the request in flight ends with 200 (got $answered)" [ "$answered" = 200 ]
linked() {
  python3 -I -c 'import json, sys
body = json.load(open(sys.argv[1]))
sys.exit(not (body["id"] == sys.argv[2] and body["account_id"] == "account-1"))' "$work/in-flight.body" "$user"
}
check "the request in flight answers with the account linked to the user" linked
wait "$stopping"
took=$(($(date +%s) - started))
check "the container stops in less than 26 s (took ${took} s)" [ "$took" -lt 26 ]
code=$(docker inspect -f '{{.State.ExitCode}}' "$id-app")
check "the exit code is 143, SIGTERM (got $code)" [ "$code" = 143 ]

docker logs "$id-app" >"$work/app.log" 2>&1 || die "docker logs failed"
# grep exits 1 when nothing matches, more when it could not search.
errors=$(grep -E '"level":"(error|fatal|ERROR|FATAL)"|After Shutdown' "$work/app.log") || [ $? -eq 1 ] || die "the log was not searched"
check "no errors in the log${errors:+: $errors}" [ -z "$errors" ]
# The two events of the user: delivered, or due again within the backoff.
rows=$(docker exec "$id-pg" psql -qtA -U postgres -d blueprint -c "SELECT count(*) FROM outbox
  WHERE status = 'SENT' OR (status = 'PENDING' AND attempts < 10 AND next_attempt_at <= now() + interval '5 minutes')")
check "the events published before stopping are still in the outbox (got $rows of 2)" [ "$rows" = 2 ]
