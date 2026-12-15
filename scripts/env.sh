#!/usr/bin/env bash
set -euo pipefail
IRIS_PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-$HOME/.cache/iris/toolchains/jdk-21.0.13.1+2}"
export PATH="$JAVA_HOME/bin:$HOME/.cache/iris/toolchains/apache-maven-3.9.11/bin:$HOME/.cache/iris/toolchains/node-v22.16.0-linux-x64/bin:$PATH"
cd "$IRIS_PROJECT_DIR"
