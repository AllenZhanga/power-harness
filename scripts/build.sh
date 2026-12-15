#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
npm ci --prefix iris-console
npm run build --prefix iris-console
mvn -B verify
./scripts/docker.sh build -t iris:dev .
