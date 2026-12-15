#!/usr/bin/env bash
# Local operator only. Sample one active document of the default workspace.
# Read-only self-retrieval diagnostic, not a benchmark of question answering.
set -euo pipefail
source "$(dirname "$0")/env.sh"
docker_cli=./scripts/docker.sh
test "$("$docker_cli" inspect iris-server --format '{{range .Mounts}}{{if eq .Destination "/app/knowledge-index"}}{{.Name}}{{end}}{{end}}')" = iris-dev-lucene
"$docker_cli" volume inspect iris-dev-lucene >/dev/null
probe="$(mktemp -d "$IRIS_PROJECT_DIR/.run/index-probe-XXXXXXXX")"
name="iris-${probe##*/}"
echo "Probe $name" >&2
cleanup_probe() {
  if "$docker_cli" container inspect "$name" >/dev/null 2>&1; then
    "$docker_cli" rm -f "$name" >/dev/null
  fi
  rm -rf -- "$probe"
  test ! -e "$probe"
  test -z "$("$docker_cli" ps -a --filter "name=^/$name$" --format '{{.Names}}')"
}
trap cleanup_probe EXIT
trap 'exit 130' INT TERM
# Read dependencies directly from the running build, even after a local candidate package.
jar="$probe/running.zip"
"$docker_cli" cp iris-server:/app/iris.jar "$jar"
test "$(sha256sum "$jar" | cut -d' ' -f1)" = "$("$docker_cli" exec iris-server sha256sum /app/iris.jar | cut -d' ' -f1)"
python3 - "$jar" "$probe" <<'PY'
from pathlib import Path
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as jar:
    for item in jar.namelist():
        name = Path(item).name
        if item.startswith("BOOT-INF/lib/") and name.startswith(
            ("iris-knowledge-", "iris-api-", "lucene-", "jackson-core-", "jackson-annotations-", "jackson-databind-")
        ):
            (Path(sys.argv[2]) / name).write_bytes(jar.read(item))
PY
javac -proc:none -d "$probe" -cp "$probe/*" iris-knowledge/src/main/java/dev/iris/knowledge/ReciprocalRankFusion.java iris-knowledge/src/test/java/dev/iris/knowledge/KnowledgeIndexProbe.java
# Never write sampled content to a file. Use deterministic positions, independent of chunk IDs.
sql="SELECT b.id,r.id,c.id,HEX(SUBSTRING(c.content,1+FLOOR(CHAR_LENGTH(c.content)/3),24)),HEX(e.vector_bytes),HEX(SUBSTRING(c.content,1+FLOOR(CHAR_LENGTH(c.content)/2),24))
FROM iris_knowledge_base b JOIN iris_knowledge_document d ON d.knowledge_id=b.id
JOIN iris_knowledge_revision r ON r.id=d.active_revision_id
JOIN iris_knowledge_chunk c ON c.revision_id=r.id
JOIN iris_knowledge_embedding e ON e.chunk_id=c.id
WHERE b.tenant_id=1 AND d.status='active' AND r.status='ready'
AND d.id=(SELECT x.id FROM iris_knowledge_document x JOIN iris_knowledge_base k ON k.id=x.knowledge_id
WHERE k.tenant_id=1 AND x.status='active' AND x.active_revision_id IS NOT NULL
ORDER BY x.updated_at DESC,x.id LIMIT 1)
ORDER BY CRC32(CONCAT('iris-probe-v1-',c.ordinal)),c.ordinal LIMIT 100"
"$docker_cli" exec iris-dev-mysql sh -c 'MYSQL_PWD=$MYSQL_PASSWORD mysql -uiris --batch --skip-column-names iris -e "$1"' sh "$sql" |
  "$docker_cli" run --rm -i --name "$name" --network none --read-only --user "$(id -u):$(id -g)" \
    --mount "type=bind,source=$probe,target=/probe,readonly" \
    --mount type=volume,source=iris-dev-lucene,target=/index,readonly \
    --entrypoint java iris:dev -XX:-UsePerfData -Xmx256m -cp '/probe:/probe/*' dev.iris.knowledge.KnowledgeIndexProbe
