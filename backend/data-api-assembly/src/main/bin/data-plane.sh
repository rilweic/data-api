#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=env.sh
source "${SCRIPT_DIR}/env.sh"
# shellcheck source=service-common.sh
source "${SCRIPT_DIR}/service-common.sh"

dispatch_service_command "${1:-}" \
  "data-plane" \
  "${LIB_DIR}/data-api-data-plane.jar" \
  "${CONF_DIR}/data-plane.yml" \
  "${DATA_PLANE_JVM_OPTS}" \
  "${DATA_PLANE_PORT}" \
  "/actuator/health/readiness"
