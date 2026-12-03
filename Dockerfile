# ---------------------------------------------------------------------------
# Multi-stage build for the issuance portal service
# ---------------------------------------------------------------------------

# --- Stage 1: build --------------------------------------------------------
FROM docker.io/gradle:9.7.1-jdk25 AS build
ARG SKIP_TESTS=false
# Audit (build stage only). The credentials download the private audit starter from GitHub Packages. ENABLE_AUDIT
# true or false decides whether the image carries the audit; left empty, it does when there is a token.
# The token is a build argument until the shared workflows (EUD-390) pass it as a BuildKit secret (SEC-17, SEC-31).
ARG ENABLE_AUDIT
ARG GITHUB_ACTOR
ARG GITHUB_TOKEN
WORKDIR /workspace
COPY build.gradle settings.gradle ./
COPY gradle ./gradle
COPY config ./config
COPY src ./src
RUN AUDIT_FLAG="${ENABLE_AUDIT:+-PenableAudit=$ENABLE_AUDIT}"; \
    if [ "$SKIP_TESTS" = "true" ]; then \
      gradle build --no-daemon $AUDIT_FLAG -x check; \
    else \
      gradle build --no-daemon $AUDIT_FLAG; \
    fi

# --- Stage 2: runtime ------------------------------------------------------
FROM eclipse-temurin:25-jre-alpine
RUN addgroup -S nonroot && adduser -S nonroot -G nonroot
USER nonroot
WORKDIR /app
COPY --from=build /workspace/build/libs/*.jar /app/issuance-portal.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/issuance-portal.jar"]
