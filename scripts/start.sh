#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
./scripts/deps.sh
./scripts/docker.sh image inspect iris:dev >/dev/null
mkdir -p .run/media-registry
./scripts/docker.sh volume inspect iris-dev-media >/dev/null 2>&1 || ./scripts/docker.sh volume create iris-dev-media >/dev/null
if ./scripts/docker.sh container inspect iris-server >/dev/null 2>&1; then
  ./scripts/docker.sh stop iris-server >/dev/null
  ./scripts/docker.sh rm iris-server >/dev/null
fi
./scripts/docker.sh run -d --name iris-server --network iris-dev --label dev.iris=true \
  -p 127.0.0.1:8080:8080 \
  --mount "type=bind,source=$IRIS_PROJECT_DIR/.secrets,target=/run/secrets,readonly" \
  -v iris-dev-media:/app/media \
  --mount "type=bind,source=$IRIS_PROJECT_DIR/.run/media-registry,target=/run/media-registry,readonly" \
  -e IRIS_MEDIA_REGISTRY_DIR=/run/media-registry \
  -e 'IRIS_MYSQL_URL=jdbc:mysql://iris-dev-mysql:3306/iris?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8&serverTimezone=UTC' \
  -e IRIS_MYSQL_USER=iris -e IRIS_MYSQL_PASSWORD=iris_dev \
  -e "IRIS_TOOL_ALLOWED_HOSTS=${IRIS_TOOL_ALLOWED_HOSTS:-}" -e "IRIS_TOOL_PRIVATE_HOSTS=${IRIS_TOOL_PRIVATE_HOSTS:-}" -e "IRIS_TOOL_CA_FILE=${IRIS_TOOL_CA_FILE:-}" \
  -e "IRIS_EDITION=lite" \
  -e "IRIS_SECURE_COOKIE=${IRIS_SECURE_COOKIE:-false}" \
  -e "IRIS_MODEL_ALLOWED_ENDPOINTS=${IRIS_MODEL_ALLOWED_ENDPOINTS:-}" -e "IRIS_MODEL_CA_FILE=${IRIS_MODEL_CA_FILE:-}" \
  -e "IRIS_KNOWLEDGE_MAX_DOCUMENTS=${IRIS_KNOWLEDGE_MAX_DOCUMENTS:-2000}" -v iris-dev-lucene:/app/knowledge-index \
  -e "IRIS_RUN_WAIT_SECONDS=${IRIS_RUN_WAIT_SECONDS:-60}" \
  -e IRIS_REDIS_HOST=iris-dev-redis -e IRIS_REDIS_PORT=6379 -e IRIS_REDIS_PASSWORD=iris_dev_redis \
  iris:dev
for attempt in $(seq 1 45); do
  if curl -fsS http://127.0.0.1:8080/actuator/health >/dev/null 2>&1; then
    echo 'Iris is ready: http://localhost:8080/console/'
    exit 0
  fi
  sleep 1
done
./scripts/docker.sh logs --tail 40 iris-server
exit 1
