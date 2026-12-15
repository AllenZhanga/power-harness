#!/usr/bin/env bash
set -euo pipefail

SECRETS_DIR="${IRIS_SECRETS_DIR:-/run/secrets}"

random_hex() {
  local bytes="${1:-16}"
  od -An -tx1 -N "$bytes" /dev/urandom | tr -d ' \n'
}

write_secret_if_missing() {
  local name="$1"
  local value="$2"
  local path="$SECRETS_DIR/$name"
  if [[ ! -f "$path" ]]; then
    umask 0177
    printf '%s\n' "$value" > "$path"
    chmod 600 "$path"
  fi
}

if [[ "${IRIS_AUTO_INIT_SECRETS:-false}" == "true" ]]; then
  mkdir -p "$SECRETS_DIR"
  chmod 700 "$SECRETS_DIR" 2>/dev/null || true

  write_secret_if_missing "admin-password" "${IRIS_ADMIN_PASSWORD:-$(random_hex 12)}"
  write_secret_if_missing "iris-api-key" "${IRIS_API_KEY:-iris_demo_$(random_hex 16)}"
  write_secret_if_missing "encryption-key" "$(random_hex 24)"

  echo "[power-harness] Quickstart secrets ready in $SECRETS_DIR"
  echo "[power-harness] Console: http://localhost:8080/console/ (tenant: default, user: admin)"
fi

exec java -jar /app/iris.jar "$@"
