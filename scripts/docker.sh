#!/usr/bin/env bash
set -euo pipefail
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  exec docker "$@"
elif command -v distrobox-host-exec >/dev/null 2>&1; then
  exec distrobox-host-exec docker "$@"
else
  echo 'Docker is unavailable. Start Docker on the host and expose the CLI to this environment.' >&2
  exit 1
fi
