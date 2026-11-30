#!/usr/bin/env bash
# One-click setup for a fresh clone: check tools, prepare config/data, bring up Compose.
# Usage: ./scripts/setup.sh [--check | --no-up | --help]
# Run from the repository root (or any cwd; the script cds to the repo root).
# Idempotent: safe to re-run. Does not overwrite an existing config/pwfile or
# docker-compose.override.yml.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

CHECK_ONLY=0
NO_UP=0
HEALTH_TIMEOUT_SEC=120
DASHBOARD_PORT=1880

usage() {
    cat <<'EOF'
Usage: ./scripts/setup.sh [--check | --no-up | --help]

  (default)  Check prerequisites, prepare config/data, then docker compose up -d --build
             and wait for a basic health check (~120 s).
  --check    Check prerequisites only; make no changes.
  --no-up    Prepare config/data (passwords, dataset, dirs, optional port override)
             but do not start Compose.
  --help     Show this help.
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        --check) CHECK_ONLY=1 ;;
        --no-up) NO_UP=1 ;;
        --help|-h)
            usage
            exit 0
            ;;
        *)
            echo "error: unknown option: $1" >&2
            usage >&2
            exit 1
            ;;
    esac
    shift
done

have_cmd() {
    command -v "$1" >/dev/null 2>&1
}

# --- Prerequisites -----------------------------------------------------------

prereq_ok=1

require_cmd() {
    local name="$1"
    local hint="$2"
    if have_cmd "$name"; then
        echo "OK   $name ($(command -v "$name"))"
    else
        echo "MISS $name — $hint"
        prereq_ok=0
    fi
}

warn_cmd() {
    local name="$1"
    local hint="$2"
    if have_cmd "$name"; then
        echo "OK   $name ($(command -v "$name"))"
    else
        echo "WARN $name missing — $hint"
    fi
}

check_prereqs() {
    echo "=== Prerequisites ==="

    require_cmd docker \
        "install Docker Engine (or Colima + docker CLI). On macOS without Docker Desktop: install Colima, then the docker and docker-compose CLIs; put \"cliPluginsExtraDirs\": [\"/opt/homebrew/lib/docker/cli-plugins\"] in ~/.docker/config.json (see README Docker / Colima)."

    if have_cmd docker; then
        if docker compose version >/dev/null 2>&1; then
            echo "OK   docker compose ($(docker compose version --short 2>/dev/null || docker compose version | head -1))"
        else
            echo "MISS docker compose v2 — install the Compose plugin. On Colima/Homebrew Apple Silicon, set cliPluginsExtraDirs to /opt/homebrew/lib/docker/cli-plugins in ~/.docker/config.json (see README)."
            prereq_ok=0
        fi

        if docker info >/dev/null 2>&1; then
            echo "OK   Docker daemon is running"
        else
            if have_cmd colima; then
                if colima status 2>/dev/null | grep -qi 'Running'; then
                    echo "MISS Docker daemon not reachable (Colima reports running — check docker context / CLI)"
                else
                    echo "MISS Docker daemon not running — start it with: colima start"
                fi
            else
                echo "MISS Docker daemon not running — start Docker (or install/start Colima: colima start)"
            fi
            prereq_ok=0
        fi
    fi

    require_cmd mosquitto_passwd \
        "install Mosquitto tools (macOS: brew install mosquitto; Ubuntu/Debian: sudo apt install mosquitto)"
    require_cmd curl "install curl (usually preinstalled on macOS)"
    require_cmd unzip "install unzip (usually preinstalled on macOS)"

    # Optional for the post-up MQTT check; not required to prepare or start.
    if have_cmd mosquitto_sub; then
        echo "OK   mosquitto_sub ($(command -v mosquitto_sub))"
    else
        echo "WARN mosquitto_sub missing — broker subscribe check will be skipped after up"
    fi

    # Native (non-Docker) runs only.
    warn_cmd java "needed only for native Maven runs (JDK 17+); Docker Compose builds use images"
    warn_cmd mvn "needed only for native Maven runs; root and detection-alert ship ./mvnw"

    if [ "$prereq_ok" -ne 1 ]; then
        echo ""
        echo "error: fix the missing prerequisites above, then re-run." >&2
        return 1
    fi
    echo "All required prerequisites OK."
    return 0
}

# --- Prepare -----------------------------------------------------------------

port_in_use() {
    local port="$1"
    lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1
}

prepare() {
    echo ""
    echo "=== Prepare ==="

    mkdir -p data detection-alert/data
    echo "OK   data/ and detection-alert/data/ present"

    if [ -f config/pwfile ]; then
        echo "OK   config/pwfile already present (skipping generate-passwords.sh)"
    else
        echo "Creating config/pwfile via ./config/generate-passwords.sh ..."
        ./config/generate-passwords.sh
    fi

    if [ -f data/measures_v2.csv ]; then
        echo "OK   data/measures_v2.csv already present (skipping download)"
    else
        echo "Downloading dataset via ./scripts/download-dataset.sh data ..."
        ./scripts/download-dataset.sh data
    fi

    if port_in_use 1880; then
        if [ -f docker-compose.override.yml ]; then
            echo "OK   host 1880 in use; docker-compose.override.yml already present"
        else
            echo "Host 1880 is in use — copying docker-compose.override.yml.example -> docker-compose.override.yml (dashboard on 18800)"
            cp docker-compose.override.yml.example docker-compose.override.yml
        fi
        DASHBOARD_PORT=18800
    else
        if [ -f docker-compose.override.yml ] && grep -qE '18800:1880' docker-compose.override.yml 2>/dev/null; then
            DASHBOARD_PORT=18800
            echo "OK   docker-compose.override.yml maps dashboard to 18800"
        else
            DASHBOARD_PORT=1880
            echo "OK   host 1880 is free (dashboard will use 1880)"
        fi
    fi
}

dashboard_url() {
    echo "http://localhost:${DASHBOARD_PORT}/ui"
}

resolve_dashboard_port() {
    if [ -f docker-compose.override.yml ] && grep -qE '["'\'']?18800:1880["'\'']?' docker-compose.override.yml 2>/dev/null; then
        DASHBOARD_PORT=18800
    else
        DASHBOARD_PORT=1880
    fi
}

# --- Compose up + health -----------------------------------------------------

service_running() {
    local name="$1"
    docker compose ps --status running --format '{{.Service}}' 2>/dev/null | grep -qx "$name"
}

check_mosquitto_sub() {
    if ! have_cmd mosquitto_sub; then
        echo "SKIP mosquitto_sub not installed"
        return 0
    fi
    # -E exits once the broker acknowledges the subscription (auth + ACL check).
    # -W caps the wait if the broker never answers.
    if mosquitto_sub -h 127.0.0.1 -p 1883 -u dashboard -P dash_pass_2024 \
        -t 'sensors/#' -E -W 5 >/dev/null 2>&1; then
        echo "OK   mosquitto accepts dashboard subscribe"
        return 0
    fi
    echo "WAIT mosquitto dashboard subscribe not ready yet"
    return 1
}

check_dashboard_http() {
    local url
    url="$(dashboard_url)"
    if curl -fsSL -o /dev/null --max-time 5 -L "$url"; then
        echo "OK   dashboard HTTP reachable at $url"
        return 0
    fi
    echo "WAIT dashboard HTTP not reachable yet ($url)"
    return 1
}

event_store_summary() {
    docker exec mhd-event-store java -jar app.jar summary /data/events.db 2>/dev/null || true
}

required_services_up() {
    local s
    for s in mosquitto nodered detection-alert forecast event-store; do
        if ! service_running "$s"; then
            echo "WAIT service not running: $s"
            return 1
        fi
    done
    echo "OK   required services running (simulator may have exited)"
    return 0
}

wait_healthy() {
    echo ""
    echo "=== Health check (timeout ${HEALTH_TIMEOUT_SEC}s) ==="
    resolve_dashboard_port

    local deadline start now left summary count
    start="$(date +%s)"
    deadline=$((start + HEALTH_TIMEOUT_SEC))
    count=0

    while true; do
        now="$(date +%s)"
        left=$((deadline - now))
        if [ "$left" -le 0 ]; then
            break
        fi

        if required_services_up \
            && check_mosquitto_sub \
            && check_dashboard_http; then
            summary="$(event_store_summary)"
            count="$(echo "$summary" | sed -n 's/^Readings:[[:space:]]*\([0-9][0-9]*\).*/\1/p' | head -1)"
            count="${count:-0}"
            if [ "$count" -gt 0 ] 2>/dev/null; then
                echo ""
                echo "=== Event store summary ==="
                echo "$summary"
                return 0
            fi
            echo "WAIT event store readings still 0 (showing summary after timeout if needed)"
        fi
        # Short poll; avoid long sleeps in interactive use.
        sleep 2
    done

    echo ""
    echo "Health wait finished (timeout). Current status:"
    required_services_up || true
    check_mosquitto_sub || true
    check_dashboard_http || true
    echo ""
    echo "=== Event store summary ==="
    event_store_summary || echo "(could not read event store summary)"
}

print_done() {
    resolve_dashboard_port
    echo ""
    echo "=== Done ==="
    echo "Dashboard: $(dashboard_url)"
    echo "Stop with: docker compose down"
}

# --- Main --------------------------------------------------------------------

check_prereqs

if [ "$CHECK_ONLY" -eq 1 ]; then
    exit 0
fi

prepare

if [ "$NO_UP" -eq 1 ]; then
    echo ""
    echo "Prep complete (--no-up). Start later with: docker compose up -d --build"
    echo "Dashboard will be at $(dashboard_url) after up (override may remap the port)."
    exit 0
fi

echo ""
echo "=== docker compose up -d --build ==="
docker compose up -d --build

wait_healthy
print_done
