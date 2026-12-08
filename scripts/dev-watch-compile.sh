#!/usr/bin/env bash
# Lightweight auto-compile watcher for outside-IDEA Spring Boot DevTools hot reload.
# Detects edits under backend/*/src/main and triggers incremental compile/install so
# running `spring-boot:run` processes hot-restart automatically within ~1-2 seconds.

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MVN_BIN="${MVN_BIN:-mvn}"
POLL_INTERVAL="${POLL_INTERVAL:-1.5}"
STAMP_FILE="/tmp/data-api-dev-compile-$$.stamp"

cleanup() {
  rm -f "${STAMP_FILE}"
}
trap cleanup EXIT INT TERM

touch "${STAMP_FILE}"
echo "[dev-watch] Watching ${ROOT_DIR}/backend/*/src/main (poll=${POLL_INTERVAL}s, mvn=${MVN_BIN})"

while true; do
  CHANGED="$(find "${ROOT_DIR}/backend" \
    -path "*/src/main/*" \
    -type f \
    \( -name "*.java" -o -name "*.yml" -o -name "*.yaml" -o -name "*.xml" -o -name "*.properties" -o -name "*.sql" \) \
    -newer "${STAMP_FILE}" 2>/dev/null || true)"

  if [ -n "${CHANGED}" ]; then
    echo "[dev-watch] $(date '+%H:%M:%S') Detected source changes:"
    echo "${CHANGED}" | sed 's/^/  - /'
    touch "${STAMP_FILE}"
    if echo "${CHANGED}" | grep -qE "data-api-(common|domain|datasource|governance)"; then
      if "${MVN_BIN}" -f "${ROOT_DIR}/backend/pom.xml" install -DskipTests -pl data-api-common,data-api-domain,data-api-datasource,data-api-governance -q \
        && "${MVN_BIN}" -f "${ROOT_DIR}/backend/pom.xml" compile -pl data-api-control-plane,data-api-data-plane -q; then
        echo "[dev-watch] $(date '+%H:%M:%S') Library install + app compile succeeded; Spring Boot DevTools will hot-reload."
      else
        echo "[dev-watch] $(date '+%H:%M:%S') Build failed (fix errors and save again)." >&2
      fi
    else
      if "${MVN_BIN}" -f "${ROOT_DIR}/backend/pom.xml" compile -pl data-api-control-plane,data-api-data-plane -q; then
        echo "[dev-watch] $(date '+%H:%M:%S') Incremental compile succeeded; Spring Boot DevTools will hot-reload."
      else
        echo "[dev-watch] $(date '+%H:%M:%S') Compile failed (fix errors and save again)." >&2
      fi
    fi
  fi
  sleep "${POLL_INTERVAL}"
done
