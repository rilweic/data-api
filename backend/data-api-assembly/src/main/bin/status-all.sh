#!/usr/bin/env bash
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

rc=0
"${SCRIPT_DIR}/control-plane.sh" status || rc=1
"${SCRIPT_DIR}/data-plane.sh" status || rc=1
exit "${rc}"
