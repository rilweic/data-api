#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "=== Stopping Data API Platform ==="
# Stop Data Plane first to drain traffic and flush AsyncAccessLogWriter cleanly
"${SCRIPT_DIR}/data-plane.sh" stop
"${SCRIPT_DIR}/control-plane.sh" stop
echo "=== All services stopped ==="
