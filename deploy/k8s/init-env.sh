#!/bin/bash
# Only for a new installation. Keep the resulting credentials stable across releases.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
set -C
admin=$(openssl rand -hex 24)
master=$(openssl rand -hex 32)
bootstrap=$(openssl rand -hex 32)
while IFS= read -r line; do
  case "$line" in
    IRIS_ADMIN_PASSWORD=) line+="$admin" ;;
    IRIS_ENCRYPTION_KEY=) line+="$master" ;;
    IRIS_BOOTSTRAP_API_KEY=) line+="iris_bootstrap_$bootstrap" ;;
  esac
  printf '%s\n' "$line"
done < iris.env.example > iris.env
printf '%s\n' '已生成 iris.env，请填写开头 5 项连接参数。Redis 需要密码时再填写 IRIS_REDIS_PASSWORD。'
