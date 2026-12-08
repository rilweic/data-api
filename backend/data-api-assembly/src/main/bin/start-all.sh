#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "=== Starting Data API Platform ==="
# Start Control Plane first so Flyway migrations & metadata tables are ready before Data Plane cold-start
"${SCRIPT_DIR}/control-plane.sh" start
"${SCRIPT_DIR}/data-plane.sh" start
echo "=== All services started ==="
