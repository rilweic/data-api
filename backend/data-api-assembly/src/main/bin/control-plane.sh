#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=env.sh
source "${SCRIPT_DIR}/env.sh"
# shellcheck source=service-common.sh
source "${SCRIPT_DIR}/service-common.sh"

dispatch_service_command "${1:-}" \
  "control-plane" \
  "${LIB_DIR}/data-api-control-plane.jar" \
  "${CONF_DIR}/control-plane.yml" \
  "${CONTROL_PLANE_JVM_OPTS}" \
  "${CONTROL_PLANE_PORT}" \
  "/actuator/health"
