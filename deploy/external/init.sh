#!/usr/bin/env bash
# Local files only. The DBA imports iris-init.sql separately.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
if [[ ! -f compose.yaml || ! -f iris-init.sql || ! -f .env.example || ! -f REVISION ||
      -e .env || -L .env || -e .secrets || -L .secrets ]]; then
  echo '请在全新部署包目录执行，已有配置和密钥请原样保留。' >&2
  exit 1
fi
if [[ $EUID != 0 && $EUID != 1000 ]]; then
  echo '请用 root 或 UID 1000 执行。' >&2
  exit 1
fi
release=$(cut -c1-12 REVISION)
[[ $release =~ ^[0-9a-f]{12}$ ]]
command -v openssl >/dev/null
set -C
mkdir -m 700 .secrets
openssl rand -hex 32 > .secrets/admin-password
openssl rand -hex 32 > .secrets/encryption-key
token=$(openssl rand -hex 32)
printf 'iris_bootstrap_%s\n' "$token" > .secrets/iris-api-key
if [[ $EUID == 0 ]]; then
  chown 1000:1000 .secrets .secrets/{admin-password,encryption-key,iris-api-key}
fi
{ printf 'IRIS_RELEASE=%s\n' "$release"; cat .env.example; } > .env
echo '已生成 Iris 本地密钥和 .env。请填写现有 MySQL、Redis 连接参数。'
