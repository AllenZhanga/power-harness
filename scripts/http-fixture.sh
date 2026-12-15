#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
./scripts/deps.sh
mkdir -p .run/http-fixture
if [ ! -f .run/http-fixture/cert.pem ]; then
 openssl req -x509 -newkey rsa:2048 -nodes -keyout .run/http-fixture/key.pem -out .run/http-fixture/cert.pem -days 30 -subj '/CN=iris-tool-fixture' -addext 'subjectAltName=DNS:iris-tool-fixture' >/dev/null 2>&1
fi
cp scripts/fixtures/tool-server.py .run/http-fixture/server.py
cp .run/http-fixture/cert.pem .secrets/tool-test-ca.pem
chmod 600 .secrets/tool-test-ca.pem
./scripts/docker.sh rm -f iris-tool-fixture >/dev/null 2>&1 || true
./scripts/docker.sh run -d --name iris-tool-fixture --label dev.iris=true --network iris-dev --mount "type=bind,source=$IRIS_PROJECT_DIR/.run/http-fixture,target=/fixture,readonly" python:3.12-alpine python /fixture/server.py >/dev/null
