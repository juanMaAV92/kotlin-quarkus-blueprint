#!/usr/bin/env bash
# Checks the whole log chain: app container -> Docker fluentd driver -> Fluent Bit (the config of
# observability/fluent-bit) -> Loki. Exits non-zero if a check fails.
# Needs Docker and python3. Extra Gradle arguments are passed through, e.g.
# ./scripts/check-logs.sh -PuseMavenLocal
set -euo pipefail
cd "$(dirname "$0")/.."
repo=$PWD

FLUENT_BIT=public.ecr.aws/aws-observability/aws-for-fluent-bit:2.34.3.20261215 # Fluent Bit 1.9.10
LOKI=grafana/loki:2.9.4
POSTGRES=postgres:16-alpine
JRE=eclipse-temurin:25-jre-alpine

id="sdd-logs-$$-$RANDOM"
work=$(mktemp -d)
cleanup() {
  docker rm -f -v "$id-app" "$id-emit" "$id-pg" "$id-fb" "$id-loki" >/dev/null 2>&1 || true
  docker network rm "$id" >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

die() {
  echo "FAIL - $1" >&2
  for container in "$id-fb" "$id-app"; do
    echo "--- last lines of $container" >&2
    docker logs --tail 20 "$container" >&2 2>&1 || true
  done
  exit 1
}

# Retries a command every half second, up to a minute.
wait_for() {
  local what=$1
  shift
  for _ in $(seq 120); do
    if "$@" >/dev/null 2>&1; then return; fi
    sleep 0.5
  done
  die "$what did not get ready"
}

# The address on this machine of a container port published on a random one.
address() { docker port "$1" "$2" | head -n 1; }

# The jar is built here and not in the image, which needs credentials for GitHub Packages. In a copy:
# the repository's own build/ is left alone.
echo "building the application"
tar --exclude ./build --exclude ./.gradle --exclude ./.git -cf - . | tar -xf - -C "$work"
(cd "$work" && ./gradlew quarkusBuild -q --project-cache-dir "$work/.gradle" "$@")

echo "starting Loki, Fluent Bit and PostgreSQL"
docker network create "$id" >/dev/null
# Hosts go by alias: with the name of the service in front, a container name may exceed the 63 characters of a DNS label.
docker run -d --name "$id-loki" --network "$id" --network-alias loki -p 127.0.0.1::3100 "$LOKI" >/dev/null
docker run -d --name "$id-fb" --network "$id" -p 127.0.0.1::2020 \
  -v "$repo/observability/fluent-bit":/observability:ro \
  -e LOKI_HOST=loki -e LOKI_PORT=3100 -e SERVICE_NAME=blueprint -e ENVIRONMENT=check \
  --entrypoint /fluent-bit/bin/fluent-bit "$FLUENT_BIT" -H -c /observability/fluent-bit.conf >/dev/null
docker run -d --name "$id-pg" --network "$id" --network-alias pg -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=blueprint "$POSTGRES" >/dev/null
loki="http://$(address "$id-loki" 3100)"
wait_for "Fluent Bit" curl -sf "http://$(address "$id-fb" 2020)/"
wait_for "Loki" curl -sf "$loki/ready"
# Over TCP: the server that initialises the database only listens on the socket.
wait_for "PostgreSQL" docker exec "$id-pg" pg_isready -q -h 127.0.0.1 -U postgres

# The Docker daemon, not a container, sends the logs: it reaches Fluent Bit by its address in the
# network, on Linux and in Docker Desktop alike. No port to publish.
fluent_bit_ip=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$id-fb")
logging=(--log-driver fluentd --log-opt "fluentd-address=$fluent_bit_ip:24224")

echo "starting the application"
docker run -d --name "$id-app" --network "$id" -p 127.0.0.1::8080 "${logging[@]}" \
  -v "$work/build/quarkus-app":/deployments:ro \
  -e DB_HOST=pg -e DB_NAME=blueprint -e DB_USER=postgres -e DB_PASSWORD=postgres \
  -e HTTP_LOG_CLIENT_ACCOUNT=true -e HTTP_LOG_CLIENT_NOTIFICATION=true \
  "$JRE" java -jar /deployments/quarkus-run.jar >/dev/null
app="http://$(address "$id-app" 8080)"
wait_for "the application" curl -sf "$app/health/ready"

# Creates the user, checks the status and prints the trace id of the response.
create_user() {
  local headers="$work/headers" status
  status=$(curl -s -o /dev/null -D "$headers" -w '%{http_code}' -H 'Content-Type: application/json' \
    -d '{"name":"Logs","email":"logs@test.com","age":30}' "$app/users")
  [ "$status" = "$1" ] || die "POST /users answered $status instead of $1"
  tr -d '\r' <"$headers" | awk 'tolower($1) == "x-trace-id:" { print $2 }'
}
# The welcome email of the first one fails in the relay (nobody listens for it) and is logged. The
# database refuses the second one, and the framework warns about it inside the request.
created=$(create_user 201)
duplicate=$(create_user 409)

# Two lines that do not come from the application: one of the contract far over the 16 KB at which
# Docker splits, and one of plain text.
docker run --rm --name "$id-emit" "${logging[@]}" "$JRE" sh -c '
  printf "{\"time\":\"%s\",\"level\":\"info\",\"step\":\"big_line\",\"message\":\"%s\"}\n" \
    "$(date -u +%Y-%m-%dT%H:%M:%S.000Z)" "$(head -c 40000 /dev/zero | tr "\0" x)"
  echo "plain text from a container"' >/dev/null

echo "querying Loki"
python3 -I - "$loki" "$id-app" "$id-emit" "$created" "$duplicate" <<'PY'
import collections
import json
import subprocess
import sys
import time
import urllib.parse
import urllib.request

# Spellings normalize.lua maps to the levels of the contract.
ALIASES = {
    "warning": "warn",
    "severe": "error",
    "err": "error",
    "critical": "fatal",
    "trace": "debug",
    "fine": "debug",
    "finer": "debug",
    "finest": "debug",
    "config": "debug",
}


def parse(text, otherwise):
    """A line as a dict; one that is not a JSON object keeps its text in `message`."""
    try:
        line = json.loads(text)
    except ValueError:
        line = None
    return line if isinstance(line, dict) else {"message": text, **otherwise}


def records(text):
    """The lines of a container's output. Only "\n" ends one: splitlines() would also cut a JSON
    line at a U+2028 inside one of its strings."""
    return [parse(line, {}) for line in text.split("\n") if line]


def normalized(level):
    """The level as normalize.lua leaves it."""
    return ALIASES.get(level.lower(), level.lower()) if isinstance(level, str) else "unknown"


# What the Docker driver adds to each record.
COLLECTOR_FIELDS = ("container_id", "container_name", "source")


def record(line):
    """A whole line as one comparable text, every attribute included. Without what the collector
    adds; Fluent Bit's Lua filter may give back an integer as a float."""

    def value(v):
        return int(v) if isinstance(v, float) and v.is_integer() else v

    return json.dumps({k: value(v) for k, v in line.items() if k not in COLLECTOR_FIELDS}, sort_keys=True)


def expected(written):
    """The lines the application wrote, as they have to be in Loki."""
    return collections.Counter(record({**line, "level": normalized(line.get("level"))}) for line in written)


def from_container(line, name):
    return str(line.get("container_name")).lstrip("/") == name


# ---- the run ----
loki, app, emitter, created, duplicate = sys.argv[1:]
window = {"start": int((time.time() - 600) * 1e9), "end": int((time.time() + 600) * 1e9)}


def get(path, **params):
    url = f"{loki}/loki/api/v1/{path}?{urllib.parse.urlencode({**window, **params})}"
    with urllib.request.urlopen(url, timeout=10) as response:
        return json.load(response).get("data", [])


def read():
    """Every line in Loki."""
    data = get("query_range", query='{environment="check"}', limit=5000)
    streams = data.get("result", []) if data else []
    return [parse(text, {"level": "not JSON"}) for stream in streams for _, text in stream["values"]]


def output():
    """Every line the application container wrote, as Docker kept it."""
    logs = subprocess.run(["docker", "logs", app], capture_output=True, check=True)
    return records(logs.stdout.decode(errors="replace")) + records(logs.stderr.decode(errors="replace"))


def of_the_application(lines):
    # Whatever is not of the other container, with or without metadata.
    return [line for line in lines if not from_container(line, emitter)]


def warning_of_request(lines):
    return [l for l in lines if l.get("trace_id") == duplicate and l.get("step") == "framework" and l.get("level") == "warn"]


def delivery(lines):
    return [l for l in lines if l.get("step") == "outbox_relay" and l.get("handler") == "welcome-email"]


def http(lines, step, trace):
    return [l for l in lines if l.get("step") == step and l.get("trace_id") == trace]


def big(lines):
    return [l for l in lines if l.get("step") == "big_line"]


def plain(lines):
    return [l for l in lines if "plain text from a container" in l.get("message", "")]


def wait_for(ready, seconds=30):
    deadline = time.time() + seconds
    while not ready() and time.time() < deadline:
        time.sleep(1)


def everything_expected():
    lines = read()
    requests = [http(lines, "http.server", trace) for trace in (created, duplicate)]
    requests.append(http(lines, "http.client", created))
    return all(found(lines) for found in (warning_of_request, delivery, big, plain)) and all(requests)


def found():
    """The lines of the application in Loki, as records."""
    return collections.Counter(record(line) for line in of_the_application(read()))


# Lines arrive on their own time: wait for the last ones to be expected. Then the application is
# stopped, so that what it wrote is final, what it had still queued included.
wait_for(everything_expected)
subprocess.run(["docker", "stop", "-t", "30", app], capture_output=True, check=True)
written = output()
wait_for(lambda: not expected(written) - found(), seconds=30)
# And one more round, for the fragments that would come with a line that was not joined.
time.sleep(2)
lines = read()
received = of_the_application(lines)

failures = 0


def check(name, ok, detail=""):
    global failures
    failures += not ok
    print(f"ok   - {name}" if ok else f"FAIL - {name}: {detail}")


def short(found):
    return json.dumps(found[:3], ensure_ascii=False)[:600] if found else "no such line in Loki"


LEVELS = ("debug", "info", "warn", "error", "fatal")
METADATA = ("container_name", "container_id", "thread", "instance")


def nested(line):
    return any(isinstance(value, (dict, list)) for value in line.values())


def every(name, checked, wrong):
    """Passes if there is something to check and none of it is wrong."""
    bad = [line for line in checked if wrong(line)]
    check(name, checked and not bad, f"{len(bad)} of {len(checked)}: {short(bad)}" if checked else "no line to check")


in_loki = collections.Counter(record(line) for line in received)
missing = expected(written) - in_loki
unexpected = in_loki - expected(written)
check(
    "every line the application wrote is in Loki, once and with all its attributes, and nothing else of it",
    written and not missing and not unexpected,
    f"{len(written)} written; not there as written {list(missing)[:3]}; there and not written {list(unexpected)[:3]}",
)
every(
    f"every line of the application has {', '.join(METADATA)}",
    received,
    lambda l: not all(l.get(field) for field in METADATA) or not from_container(l, app),
)
every("every line of the application is flat", received, nested)
every(f"every line of the application has a level of {', '.join(LEVELS)}", received, lambda l: l.get("level") not in LEVELS)

# Fluent Bit normalises the level, so what the application itself writes is checked too, from the
# first line Quarkus logs once it has started.
start = next((i for i, l in enumerate(written) if str(l.get("message")).startswith("Installed features")), len(written))
every(
    "after the startup the application itself writes flat lines with those levels",
    written[start:],
    lambda l: nested(l) or l.get("level") not in LEVELS or not l.get("step"),
)
check(
    "a request and the framework warning it causes share trace_id",
    duplicate and warning_of_request(received),
    f"no warning with trace_id {duplicate}",
)
sent = delivery(received)
check(
    "the outbox delivery logs with the trace_id of the request that created it",
    sent and all(l.get("trace_id") == created and l.get("span_id") for l in sent),
    f"expected trace_id {created}: {short(sent)}",
)


def located(line):
    """Where the line was written and the trace it belongs to."""
    return all(line.get(field) for field in ("container_name", "thread", "trace_id", "span_id"))


for trace, status in ((created, 201), (duplicate, 409)):
    incoming = http(received, "http.server", trace)
    check(
        f"the request answered {status} leaves one http.server line, with container, thread and trace",
        len(incoming) == 1
        and located(incoming[0])
        and (incoming[0].get("method"), incoming[0].get("route"), incoming[0].get("status")) == ("POST", "/users", status),
        short(incoming),
    )
# Nobody listens for the welcome email: the line of a call with no answer, one per attempt.
outgoing = http(received, "http.client", created)
check(
    "the outbound call of the delivery leaves http.client lines in the trace of its request, with container and thread",
    outgoing
    and all(
        located(l) and l.get("route") == "/notifications" and l.get("error_type") and "status" not in l for l in outgoing
    ),
    short(outgoing),
)
whole = big(lines)
check(
    "a 40 KB line arrives whole",
    len(whole) == 1 and whole[0].get("message") == "x" * 40000 and whole[0].get("level") == "info",
    f"{len(whole)} lines, message of {len(whole[0].get('message', '')) if whole else 0} characters",
)
text = plain(lines)
check(
    'plain text arrives with level="unknown"',
    len(text) == 1 and text[0].get("level") == "unknown",
    short(text),
)
labels = sorted(get("labels"))
check("the labels are only service, environment and level", labels == ["environment", "level", "service"], f"labels: {labels}")

print(f"{len(lines)} lines in Loki")
sys.exit(1 if failures else 0)
PY
