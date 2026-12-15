# syntax=docker/dockerfile:1.7
FROM --platform=$BUILDPLATFORM node:22-alpine AS console-builder
WORKDIR /src/iris-console
COPY iris-console/package.json iris-console/package-lock.json ./
RUN npm ci
COPY iris-console ./
RUN npm run build

FROM --platform=$BUILDPLATFORM maven:3.9.11-eclipse-temurin-21 AS java-builder
WORKDIR /src
ARG MAVEN_MIRROR_URL=""
COPY . .
COPY --from=console-builder /src/iris-console/dist ./iris-console/dist
RUN --mount=type=cache,target=/root/.m2/repository \
    set -eux; \
    OPTS="-B -DskipTests -pl iris-server -am"; \
    if [ -n "$MAVEN_MIRROR_URL" ]; then \
      mkdir -p /root/.m2; \
      printf '<settings><mirrors><mirror><id>custom</id><mirrorOf>central</mirrorOf><url>%s</url></mirror></mirrors></settings>\n' "$MAVEN_MIRROR_URL" > /root/.m2/settings-custom.xml; \
      OPTS="$OPTS -s /root/.m2/settings-custom.xml"; \
    fi; \
    mvn $OPTS package

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN mkdir -p /app/media /app/knowledge-index /run/secrets \
  && chown -R 1000:1000 /app /run/secrets
COPY --from=java-builder /src/iris-server/target/iris-server-0.1.0-SNAPSHOT.jar /app/iris.jar
COPY deploy/docker-entrypoint.sh /app/docker-entrypoint.sh
RUN chmod +x /app/docker-entrypoint.sh
ENV IRIS_SECRETS_DIR=/run/secrets \
    IRIS_MEDIA_DIR=/app/media \
    IRIS_KNOWLEDGE_INDEX_DIR=/app/knowledge-index \
    TZ=UTC
EXPOSE 8080 5005
HEALTHCHECK --interval=15s --timeout=5s --start-period=30s \
  CMD ["bash","-c","exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /actuator/health HTTP/1.0\\r\\nHost: localhost\\r\\n\\r\\n' >&3 && read -r status <&3 && [[ \"$status\" == *' 200 '* ]]"]
USER 1000:1000
ENTRYPOINT ["/app/docker-entrypoint.sh"]
