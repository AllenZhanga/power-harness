#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
docker_cmd=./scripts/docker.sh
"$docker_cmd" network inspect iris-dev >/dev/null 2>&1 || "$docker_cmd" network create iris-dev >/dev/null
for service in mysql redis; do
  name="iris-dev-$service"
  if "$docker_cmd" container inspect "$name" >/dev/null 2>&1; then
    "$docker_cmd" start "$name" >/dev/null
    "$docker_cmd" network connect iris-dev "$name" >/dev/null 2>&1 || true
  elif [ "$service" = mysql ]; then
    "$docker_cmd" run -d --name "$name" --network iris-dev --label dev.iris=true -p 127.0.0.1:13306:3306 -e MYSQL_ROOT_PASSWORD=iris_dev_root -e MYSQL_DATABASE=iris -e MYSQL_USER=iris -e MYSQL_PASSWORD=iris_dev -v iris-dev-mysql:/var/lib/mysql mysql:5.7.44 --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci --max-allowed-packet=64M >/dev/null
  else
    "$docker_cmd" run -d --name "$name" --network iris-dev --label dev.iris=true -p 127.0.0.1:16379:6379 -v iris-dev-redis:/data redis:7.4.2-alpine redis-server --appendonly yes --requirepass iris_dev_redis >/dev/null
  fi
done
for attempt in $(seq 1 60); do
  if "$docker_cmd" exec iris-dev-mysql sh -c 'MYSQL_PWD=iris_dev_root mysqladmin -uroot ping --silent' >/dev/null 2>&1 && "$docker_cmd" exec iris-dev-redis redis-cli -a iris_dev_redis --no-auth-warning ping >/dev/null 2>&1; then
    "$docker_cmd" exec iris-dev-mysql sh -c 'MYSQL_PWD=iris_dev_root mysql -uroot -e "SET GLOBAL max_allowed_packet=67108864"' >/dev/null
    echo 'MySQL 5.7 and Redis started (localhost:13306 / localhost:16379).'
    exit 0
  fi
  sleep 1
done
echo 'Dependency health check failed.' >&2
exit 1
