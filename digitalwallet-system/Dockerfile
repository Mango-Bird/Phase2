# Stage 1: Build JAR File using Eclipse Temurin JDK 21 Alpine
FROM eclipse-temurin:21-jdk-alpine AS builder
WORKDIR /workspace

# Cache Gradle wrapper and dependencies
COPY gradlew .
COPY gradle gradle
COPY build.gradle settings.gradle ./
RUN chmod +x gradlew && ./gradlew dependencies --no-daemon || true

# Copy source and build executable bootJar
COPY src src
RUN ./gradlew bootJar --no-daemon -x test

# Stage 2: Minimalist Lightweight JRE 21 Runtime Container
FROM eclipse-temurin:21-jre-alpine

ARG APP_SOURCE_SHA=unknown
ARG APP_SOURCE_FINGERPRINT=unknown

LABEL maintainer="SAUETDigitalWallet" \
      description="Digital Wallet System - Spring Boot 4 / JDK 21" \
      org.opencontainers.image.revision="${APP_SOURCE_SHA}" \
      io.mangobird.phase2.source-fingerprint="${APP_SOURCE_FINGERPRINT}"

WORKDIR /app

# Install curl for healthcheck, then create non-privileged user
RUN apk add --no-cache curl \
    && addgroup -S appgroup && adduser -S appuser -G appgroup

COPY --from=builder /workspace/build/libs/*.jar app.jar
RUN chown -R appuser:appgroup /app

USER appuser

EXPOSE 8080 9091

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD curl -fsS http://127.0.0.1:9091/actuator/health/liveness || exit 1

ENTRYPOINT ["java", \
    "-XX:+UseContainerSupport", \
    "-XX:MaxRAMPercentage=75.0", \
    "-XX:+UseG1GC", \
    "-XX:+OptimizeStringConcat", \
    "-Djava.security.egd=file:/dev/./urandom", \
    "-jar", "app.jar"]
