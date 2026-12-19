# API Gateway Dockerfile
# Kotlin/Spring Boot with Cloud Gateway

FROM eclipse-temurin:21-jdk-alpine AS build

# Build context: the repository root (see Dockerfile.dockerignore beside this file). The
# service includes lib/docintel-identity-kotlin as a Gradle build by relative path, so both
# keep the places they have in the repository.
WORKDIR /app
COPY lib/docintel-identity-kotlin/build.gradle.kts lib/docintel-identity-kotlin/settings.gradle.kts ./lib/docintel-identity-kotlin/

WORKDIR /app/services/api-gateway

# gradle-wrapper.jar is committed — no curl needed.
COPY services/api-gateway/build.gradle.kts services/api-gateway/settings.gradle.kts ./
COPY services/api-gateway/gradle ./gradle
COPY services/api-gateway/gradlew ./
RUN chmod +x gradlew

# Resolve deps with a persistent Gradle cache (like ~/.gradle on the host).
# sharing=locked serializes access to the shared cache so parallel service
# builds don't fight over Gradle's journal lock (they share one cache, deps
# download once). vfs.watch=false avoids Gradle's file-watcher, which is flaky
# on BuildKit cache mounts and under cross-arch (amd64-on-arm64) emulation.
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew dependencies --no-daemon -Dorg.gradle.vfs.watch=false || true

COPY lib/docintel-identity-kotlin/src /app/lib/docintel-identity-kotlin/src
COPY services/api-gateway/src ./src
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew bootJar --no-daemon -Dorg.gradle.vfs.watch=false

FROM eclipse-temurin:21-jre-alpine

# OS package fixes reach Alpine's index before the base image is rebuilt, so the
# packages are upgraded here. The layer is cached like any other: a new value of
# OS_PACKAGES_AS_OF (CI passes the ISO week) or `docker compose build --no-cache`
# runs it again.
ARG OS_PACKAGES_AS_OF=unset
RUN apk upgrade --no-cache

WORKDIR /app

COPY --from=build /app/services/api-gateway/build/libs/*.jar app.jar

RUN addgroup -S appgroup && adduser -S appuser -G appgroup
USER appuser

# 8080: API (published by compose). 9080: actuator, for the healthcheck and Prometheus only.
EXPOSE 8080 9080

HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
    CMD wget -q --spider http://localhost:9080/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "app.jar"]
