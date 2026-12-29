# syntax=docker/dockerfile:1.7
FROM eclipse-temurin:25-jdk-alpine AS builder

RUN apk add --no-cache git ca-certificates && \
    update-ca-certificates

WORKDIR /app

COPY gradlew .
RUN chmod +x gradlew
COPY gradle gradle
COPY build.gradle.kts settings.gradle.kts gradle.properties ./

# GitHub Packages credentials come as BuildKit secrets: never stored in a layer.
RUN --mount=type=secret,id=gh_user --mount=type=secret,id=gh_token \
    GITHUB_USERNAME="$(cat /run/secrets/gh_user)" GITHUB_TOKEN="$(cat /run/secrets/gh_token)" \
    ./gradlew dependencies --no-daemon > /dev/null

COPY src src
RUN --mount=type=secret,id=gh_user --mount=type=secret,id=gh_token \
    GITHUB_USERNAME="$(cat /run/secrets/gh_user)" GITHUB_TOKEN="$(cat /run/secrets/gh_token)" \
    ./gradlew quarkusBuild -Dquarkus.package.jar.type=fast-jar --no-daemon

FROM eclipse-temurin:25-jre-alpine

RUN addgroup -S quarkus && adduser -S quarkus -G quarkus

WORKDIR /deployments
RUN chown quarkus:quarkus /deployments

COPY --from=builder --chown=quarkus:quarkus /app/build/quarkus-app/lib/ ./lib/
COPY --from=builder --chown=quarkus:quarkus /app/build/quarkus-app/quarkus/ ./quarkus/
COPY --from=builder --chown=quarkus:quarkus /app/build/quarkus-app/app/ ./app/
COPY --from=builder --chown=quarkus:quarkus /app/build/quarkus-app/*.jar ./

USER quarkus
EXPOSE 8080
HEALTHCHECK NONE

ENV QUARKUS_PROFILE=prod
ENV JAVA_OPTS="-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError"
# sh -c so $JAVA_OPTS expands; exec so java is PID 1 and receives SIGTERM.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar quarkus-run.jar"]
