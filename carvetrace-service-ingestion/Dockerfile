# Multi-stage Dockerfile for carvetrace-service-ingestion.
#
# Stage 1 : build the jar via Maven (JDK 21).
# Stage 2 : distroless Java 21 nonroot runtime with actuator-based HEALTHCHECK.
#
# Build : docker build -t carvetrace-service-ingestion:0.4.0 .
# Run   : docker run --rm \
#           -v /path/to/keys:/etc/carvetrace/keys \
#           -v carvetrace-data:/var/lib/carvetrace \
#           -e CARVETRACE_INGESTION_KEY_PATH=/etc/carvetrace/keys/producer-key.pem \
#           -e CARVETRACE_INGESTION_DATA_DIR=/var/lib/carvetrace/chain \
#           -e CARVETRACE_INGESTION_BUFFER_DIR=/var/lib/carvetrace/buffer \
#           -e CARVETRACE_INGESTION_BUFFER_FULL_POLICY=REJECT \
#           -p 8080:8080 \
#           carvetrace-service-ingestion:0.4.0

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

HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD ["/busybox/wget", "--quiet", "--spider", "http://localhost:8080/actuator/health"]

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
