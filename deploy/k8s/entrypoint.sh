#!/bin/bash
# Translate environment variables to Iris's tenant-scoped secret references.
set -euo pipefail
umask 077
fail() { printf 'Iris configuration error: %s\n' "$1" >&2; exit 1; }
for name in IRIS_MYSQL_URL IRIS_MYSQL_USER IRIS_MYSQL_PASSWORD IRIS_REDIS_HOST \
            IRIS_REDIS_DATABASE IRIS_ADMIN_PASSWORD IRIS_ENCRYPTION_KEY IRIS_BOOTSTRAP_API_KEY; do
  [[ ${!name:-} =~ [^[:space:]] ]] || fail "missing $name"
done
[[ $IRIS_BOOTSTRAP_API_KEY =~ ^iris_[a-zA-Z0-9-]{1,64}_[a-zA-Z0-9_-]+$ ]] || fail 'invalid IRIS_BOOTSTRAP_API_KEY'
[[ $IRIS_REDIS_DATABASE =~ ^[0-9]+$ ]] || fail 'invalid IRIS_REDIS_DATABASE'
export SPRING_DATA_REDIS_DATABASE="$IRIS_REDIS_DATABASE"
export SPRING_DATA_REDIS_SSL_ENABLED="${IRIS_REDIS_TLS:-false}"
export SPRING_DATA_REDIS_USERNAME="${IRIS_REDIS_USERNAME:-}"
# Each container launch receives a clean directory, even after a Pod-local restart.
IRIS_SECRETS_DIR=$(mktemp -d /tmp/iris-secrets.XXXXXXXXXX)
export IRIS_SECRETS_DIR
write_secret() {
  local var=$1 path=$2
  [[ ${!var} =~ [^[:space:]] ]] || fail "empty $var"
  printf '%s' "${!var}" > "$path"
  unset "$var"
}
write_secret IRIS_ADMIN_PASSWORD "$IRIS_SECRETS_DIR/admin-password"
write_secret IRIS_ENCRYPTION_KEY "$IRIS_SECRETS_DIR/encryption-key"
write_secret IRIS_BOOTSTRAP_API_KEY "$IRIS_SECRETS_DIR/iris-api-key"
if [[ -n ${IRIS_OIDC_CLIENT_SECRET:-} ]]; then
  write_secret IRIS_OIDC_CLIENT_SECRET "$IRIS_SECRETS_DIR/oidc-client-secret"
fi
# IRIS_SECRET_2__DEEPSEEK_API_KEY -> tenants/2/deepseek-api-key
for name in "${!IRIS_SECRET_@}"; do
  [[ $name =~ ^IRIS_SECRET_([1-9][0-9]*)__([A-Z0-9]+(_[A-Z0-9]+)*)$ ]] || fail "invalid reference $name"
  tenant=${BASH_REMATCH[1]}
  ref=${BASH_REMATCH[2],,}
  ref=${ref//_/-}
  (( ${#ref} <= 64 )) || fail "reference too long: $name"
  case "$ref" in
    admin-password|iris-api-key|encryption-key|oidc-client-secret) fail "reserved reference $name" ;;
  esac
  dir=$IRIS_SECRETS_DIR
  if [[ $tenant != 1 ]]; then
    dir="$dir/tenants/$tenant"
    mkdir -p "$dir"
  fi
  write_secret "$name" "$dir/$ref"
done
exec java -jar /app/iris.jar
