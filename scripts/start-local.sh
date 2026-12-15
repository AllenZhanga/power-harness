#!/usr/bin/env bash
# Load this machine's operator-owned deployment settings before recreating Iris.
set -euo pipefail
source "$(dirname "$0")/env.sh"
if [[ ! -f .env ]]; then
  echo 'Create .env with local IRIS_* deployment settings first.' >&2
  exit 1
fi
set -a
source .env
set +a
exec ./scripts/start.sh
