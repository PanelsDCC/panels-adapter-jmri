#!/usr/bin/env bash
# panels-dev is deb-only. This entrypoint forwards to install-panels-dev-deb.sh.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
echo "panels-dev: using .deb install only (panelsdcc-connect-dev is not deployed)." >&2
exec "$SCRIPT_DIR/install-panels-dev-deb.sh" "$@"