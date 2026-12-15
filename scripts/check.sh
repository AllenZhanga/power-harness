#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
mkdir -p .run
npm run build --prefix iris-console > .run/frontend-build.log 2>&1
mvn -B verify > .run/unit-tests.log 2>&1
./scripts/docker.sh build -t iris:dev . > .run/docker-build.log 2>&1
./scripts/http-fixture.sh > .run/http-fixture-start.log 2>&1
IRIS_TOOL_ALLOWED_HOSTS=iris-tool-fixture IRIS_TOOL_PRIVATE_HOSTS=iris-tool-fixture IRIS_TOOL_CA_FILE=/run/secrets/tool-test-ca.pem IRIS_MODEL_ALLOWED_ENDPOINTS=https://iris-tool-fixture:8443/v1,https://iris-tool-fixture:8443/relay/v1,https://api.deepseek.com/v1 IRIS_MODEL_CA_FILE=/run/secrets/tool-test-ca.pem ./scripts/start.sh > .run/docker-start.log 2>&1
IRIS_LOCAL_SHA="$(sha256sum iris-server/target/iris-server-0.1.0-SNAPSHOT.jar | cut -d' ' -f1)"
IRIS_CONTAINER_SHA="$(./scripts/docker.sh exec iris-server sha256sum /app/iris.jar | cut -d' ' -f1)"
if [ "$IRIS_LOCAL_SHA" != "$IRIS_CONTAINER_SHA" ]; then
  echo 'Container artifact differs from the verified build.' >&2
  exit 1
fi
printf '%s\n' "$IRIS_LOCAL_SHA" > .run/verified-jar-sha256
cleanup_test_configs() { python3 scripts/clean-test-configs.py > .run/cleanup.log 2>&1; }
trap 'cleanup_test_configs || true' ERR
python3 scripts/api-smoke.py > .run/api-tests.log 2>&1
if [ -f scripts/extended-api-tests.py ]; then python3 scripts/extended-api-tests.py > .run/extended-api-tests.log 2>&1; fi
if [ -f scripts/review-api-tests.py ]; then python3 scripts/review-api-tests.py > .run/review-api-tests.log 2>&1; fi
python3 scripts/runtime-contract-tests.py > .run/runtime-contract-tests.log 2>&1
python3 scripts/dialogue-api-tests.py > .run/dialogue-api-tests.log 2>&1
python3 scripts/simple-core-tests.py > .run/simple-core-tests.log 2>&1
python3 scripts/config-preview-tests.py > .run/config-preview-tests.log 2>&1
python3 scripts/history-api-tests.py > .run/history-api-tests.log 2>&1
python3 scripts/evidence-api-tests.py > .run/evidence-api-tests.log 2>&1
python3 scripts/guardrail-api-tests.py > .run/guardrail-api-tests.log 2>&1
python3 scripts/private-model-context-tests.py > .run/private-model-context-tests.log 2>&1
python3 scripts/blocking-api-tests.py > .run/blocking-api-tests.log 2>&1
npm run test:e2e --prefix iris-console > .run/browser-tests.log 2>&1
cleanup_test_configs
trap - ERR
echo 'Build, Docker artifact verification, API and browser tests passed.'
