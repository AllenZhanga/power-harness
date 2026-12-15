FROM eclipse-temurin:21-jre
WORKDIR /app
RUN mkdir -p /app/media /app/knowledge-index && chown 1000:1000 /app/media /app/knowledge-index
COPY iris-server/target/iris-server-0.1.0-SNAPSHOT.jar /app/iris.jar
COPY deploy/k8s/entrypoint.sh /app/entrypoint.sh
ENV IRIS_MEDIA_DIR=/app/media IRIS_KNOWLEDGE_INDEX_DIR=/app/knowledge-index TZ=UTC \
    IRIS_PORT=8080 IRIS_REDIS_PORT=6379 IRIS_REDIS_PASSWORD="" \
    IRIS_SECURE_COOKIE=true SERVER_FORWARD_HEADERS_STRATEGY=framework \
    SPRING_FLYWAY_ENABLED=false MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED=true \
    MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE=readinessState,db,redis
EXPOSE 8080
USER 1000:1000
ENTRYPOINT ["/app/entrypoint.sh"]
