#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
./scripts/deps.sh
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5005"
exec java -jar iris-server/target/iris-server-0.1.0-SNAPSHOT.jar
