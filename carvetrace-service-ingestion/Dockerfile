# Multi-stage Dockerfile for carvetrace-service-ingestion.
#
# Stage 1 : build the jar via Maven (JDK 21).
# Stage 2 : distroless Java 21 nonroot runtime with actuator-based HEALTHCHECK.
#
# Build : docker build -t carvetrace-service-ingestion:0.4.0 .
#
# Run (production, mTLS default) :
#   docker run --rm \
#     -v /path/to/keys:/etc/carvetrace/keys \
#     -v /path/to/tls:/etc/carvetrace/tls \
#     -v carvetrace-data:/var/lib/carvetrace \
#     -e CARVETRACE_INGESTION_KEY_PATH=/etc/carvetrace/keys/producer-key.pem \
#     -e CARVETRACE_INGESTION_DATA_DIR=/var/lib/carvetrace/chain \
#     -e CARVETRACE_INGESTION_BUFFER_DIR=/var/lib/carvetrace/buffer \
#     -e CARVETRACE_INGESTION_BUFFER_FULL_POLICY=REJECT \
#     -e SERVER_SSL_KEY_STORE=/etc/carvetrace/tls/server.p12 \
#     -e SERVER_SSL_KEY_STORE_PASSWORD=changeit-via-secret \
#     -e SERVER_SSL_TRUST_STORE=/etc/carvetrace/tls/clients-ca.p12 \
#     -e SERVER_SSL_TRUST_STORE_PASSWORD=changeit-via-secret \
#     -p 8443:8443 -p 8081:8081 \
#     carvetrace-service-ingestion:0.4.0
#
# Run (local dev, plain HTTP — NEVER in production) :
#   docker run --rm -e SPRING_PROFILES_ACTIVE=dev -p 8080:8080 ...

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace

COPY pom.xml ./
RUN --mount=type=cache,target=/root/.m2 mvn -q dependency:go-offline -DskipTests

COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -q package -DskipTests

# ----------------------------------------------------------------------------

FROM gcr.io/distroless/java21-debian12:nonroot
WORKDIR /app

COPY --from=build /workspace/target/carvetrace-service-ingestion-*.jar /app/app.jar

ENV JAVA_TOOL_OPTIONS="-XX:+UseG1GC -XX:MaxRAMPercentage=75.0"

# Volume hints — operators mount these.
VOLUME ["/var/lib/carvetrace", "/etc/carvetrace/keys"]

# Healthcheck hits the management port (plain HTTP, no client cert required) — k8s liveness
# / readiness probes use this same endpoint. The main port (8443) requires mTLS by default,
# so probes against it would fail the TLS handshake.
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD ["/busybox/wget", "--quiet", "--spider", "http://localhost:8081/actuator/health"]

EXPOSE 8443 8081
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
