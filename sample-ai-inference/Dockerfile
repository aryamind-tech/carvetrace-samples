# Multi-stage Dockerfile for sample-ai-inference.
#
# Stage 1: build the fat jar via Maven (JDK 21).
# Stage 2: distroless Java 21 runtime, non-root, with a HEALTHCHECK.
#
# Build: docker build -t carvetrace-sample-ai-inference:0.1.0 .
# Run:   docker run --rm -v /path/to/keys:/etc/carvetrace/keys:ro \
#                  -e CARVETRACE_DATA_DIR=/var/lib/carvetrace \
#                  -v carvetrace-data:/var/lib/carvetrace \
#                  carvetrace-sample-ai-inference:0.1.0
#
# Note: this is a sample app, not the full producer. The same Dockerfile
# pattern (multi-stage + distroless + non-root + healthcheck + tunable
# JVM opts via env) works for any CarveTrace producer.

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace

# Resolve deps first for better layer caching.
COPY pom.xml ./
RUN --mount=type=cache,target=/root/.m2 mvn -q dependency:go-offline -DskipTests

# Then build.
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -q package -DskipTests -Dcheckstyle.skip

# ----------------------------------------------------------------------------

FROM gcr.io/distroless/java21-debian12:nonroot
WORKDIR /app

# Non-root by default in the distroless image (uid 65532).
COPY --from=build /workspace/target/sample-ai-inference-*.jar /app/app.jar

# Default data location — operators override via -e CARVETRACE_DATA_DIR=...
ENV CARVETRACE_DATA_DIR=/var/lib/carvetrace \
    CARVETRACE_LOG_FORMAT=json \
    JAVA_TOOL_OPTIONS="-XX:+UseG1GC -XX:MaxRAMPercentage=75.0"

# Volume hints — Kubernetes / Docker mount these.
VOLUME ["/var/lib/carvetrace", "/etc/carvetrace/keys"]

# Health check via the actuator endpoint (assumes spring-boot-starter-actuator
# is on the application classpath — true for the sample). Compose / Kubernetes
# can use this as readiness gate.
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD ["/busybox/wget", "--quiet", "--spider", "http://localhost:8080/actuator/health"]

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
