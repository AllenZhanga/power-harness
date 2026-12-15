#!/usr/bin/env bash
# Run only in a new release directory on a rootful Docker host.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
if [[ ! -f compose.yaml || ! -f compose.override.yaml || ! -f REVISION ||
      -e .env || -L .env || -e .secrets || -L .secrets ]]; then
  echo "请使用已解压的全新部署包。已有环境请保留原配置和密钥。" >&2
  exit 1
fi
if [[ $EUID != 0 && $EUID != 1000 ]]; then
  echo "请使用 root 或 UID 1000 执行初始化。" >&2
  exit 1
fi
release=$(cut -c1-12 REVISION)
[[ "$release" =~ ^[0-9a-f]{12}$ ]]
command -v openssl >/dev/null
mkdir -m 700 .secrets
set -C
for key in admin-password encryption-key; do
  openssl rand -hex 32 > ".secrets/$key"
done
token=$(openssl rand -hex 32)
printf 'iris_bootstrap_%s\n' "$token" > .secrets/iris-api-key
if [[ $EUID == 0 ]]; then
  chown 1000:1000 .secrets .secrets/{admin-password,encryption-key,iris-api-key}
fi
{
  printf 'COMPOSE_PROJECT_NAME=iris-online\nIRIS_RELEASE=%s\n' "$release"
  for key in IRIS_MYSQL_ROOT_PASSWORD IRIS_MYSQL_PASSWORD IRIS_REDIS_PASSWORD; do
    token=$(openssl rand -hex 32)
    printf '%s=%s\n' "$key" "$token"
  done
  printf '%s\n' IRIS_EDITION=lite IRIS_MULTI_TENANT=true IRIS_ORGANIZATION=false \
    IRIS_RUN_WAIT_SECONDS=60 IRIS_MODEL_ALLOWED_ENDPOINTS= IRIS_TOOL_ALLOWED_HOSTS=
} > .env
echo "初始化完成。请按手册核对部署模式，另行配置模型密钥。"
