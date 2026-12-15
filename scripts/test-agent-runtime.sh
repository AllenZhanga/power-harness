#!/usr/bin/env bash
# Disposable MySQL 5.7 only. No Iris server, Redis, provider keys or persistent volumes.
set -euo pipefail
source "$(dirname "$0")/env.sh"
module=iris-server
tests=AgentRuntimeDatabaseTest,AgentRuntimeTest,PendingResponseTest,ContextAssemblerTest,ToolContextsTest,ReplyGuardrailTest
if [[ "${1:-}" == "--agent-experience" ]]; then
  tests=AgentRuntimeDatabaseTest,ContextAssemblerTest,SkillBundleImporterTest
elif [[ "${1:-}" == "--knowledge" ]]; then
  module=iris-knowledge
  tests=KnowledgeDatabaseTest,LuceneKnowledgeIndexTest,DocumentParserTest
elif [[ "${1:-}" == "--quality" ]]; then
  tests=AgentRuntimeDatabaseTest,AgentRuntimeTest,ReplyGuardrailTest,PendingResponseTest,ContextAssemblerTest,KnowledgeDatabaseTest,LuceneKnowledgeIndexTest
elif [[ "${1:-}" == "--quotas" ]]; then
  tests=AgentRuntimeDatabaseTest,KnowledgeDatabaseTest,RetrievalModelsTest,IdentityPolicyTest,ToolContextsTest,MediaStoreTest
elif [[ "${1:-}" == "--identity" ]]; then
  tests=IdentityPolicyTest,AgentRuntimeDatabaseTest,ToolContextsTest,PublicControllerTest,KnowledgeDatabaseTest
fi
name="iris-runtime-test-$(cat /proc/sys/kernel/random/uuid)"
export IRIS_RUNTIME_TEST_PASSWORD="$(cat /proc/sys/kernel/random/uuid)"
docker_cli="$PWD/scripts/docker.sh"
cleanup_runtime_fixture() {
  if "$docker_cli" inspect "$name" >/dev/null 2>&1; then
    "$docker_cli" stop --time 5 "$name" >/dev/null
  fi
  local remaining
  for attempt in {1..20}; do
    remaining="$("$docker_cli" ps -a --filter "name=^/${name}$" --format '{{.Names}}')"
    if [[ -z "$remaining" ]]; then break; fi
    sleep 0.25
  done
  test -z "$remaining" || { echo "Fixture still present: $remaining" >&2; exit 1; }
  echo "Removed $name and its temporary database"
}
trap cleanup_runtime_fixture EXIT
trap 'exit 130' INT TERM
echo "Starting $name"
"$docker_cli" run --rm --detach --name "$name" --tmpfs /var/lib/mysql:rw,nosuid,size=512m \
  --publish 127.0.0.1::3306 -e MYSQL_RANDOM_ROOT_PASSWORD=yes \
  -e MYSQL_DATABASE=iris_runtime_test -e MYSQL_USER=runtime_test \
  -e MYSQL_PASSWORD="$IRIS_RUNTIME_TEST_PASSWORD" mysql:5.7.44 \
  --character-set-server=utf8mb4 --collation-server=utf8mb4_bin >/dev/null
IRIS_RUNTIME_TEST_PORT=$("$docker_cli" port "$name" 3306/tcp | cut -d: -f2)
export IRIS_RUNTIME_TEST_PORT
for attempt in {1..60}; do
  if "$docker_cli" exec "$name" sh -c 'MYSQL_PWD=$MYSQL_PASSWORD mysql -h127.0.0.1 -uruntime_test iris_runtime_test -e "SELECT 1"' >/dev/null 2>&1; then
    mvn -q -pl "$module" -am -Dsurefire.failIfNoSpecifiedTests=false \
      -Dtest="$tests" test
    exit 0
  fi
  sleep 1
done
echo 'Temporary database failed to start' >&2
exit 1
