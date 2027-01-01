#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

export PI_OVERLAY_SERVER_URL="${PI_OVERLAY_SERVER_URL:-http://127.0.0.1:7676}"
export PI_OVERLAY_ADB_SERIAL="${PI_OVERLAY_ADB_SERIAL:-}"
export PI_OVERLAY_BEARER_TOKEN="${PI_OVERLAY_BEARER_TOKEN:-}"

MODE="${1:-offline}"

case "$MODE" in
  offline)
    python3 -m pytest -m "not device and not api and not interactive"
    ;;
  api)
    python3 -m pytest -m "api and not device"
    ;;
  device)
    if [[ -z "$PI_OVERLAY_ADB_SERIAL" ]]; then
      echo "ERROR: set PI_OVERLAY_ADB_SERIAL (e.g. 172.22.2.3:33363)" >&2
      exit 2
    fi
    adb connect "$PI_OVERLAY_ADB_SERIAL" >/dev/null || true
    python3 -m pytest -m "device and not interactive"
    ;;
  all)
    python3 -m pytest
    ;;
  *)
    echo "Usage: $0 [offline|api|device|all]" >&2
    exit 1
    ;;
esac
