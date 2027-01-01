# Multi-stage Dockerfile for the AgentOS service.
#
# Build context: the agentos/ directory, e.g. from the repository root
#   docker build -f agentos/agentos-service/Dockerfile -t agentos-service:latest agentos
# (docker-compose.yml, scripts/build.sh and scripts/verify-container.sh do the same).
#
# Base images are pinned by digest: the multi-arch index digest of the tag named in the comment above each FROM.
# To update one, resolve the new digest of its tag and change both stages together. The JDK major version must stay
# equal to `java` in gradle/libs.versions.toml (checked by DockerfileAlignmentUnitSpec).
#
# Runtime defaults: the container listens on every interface, so it only starts in `auth` mode and needs the shared
# gateway token (AGENTOS_SECURITY_GATEWAY_TOKEN, at least 32 characters). Without it the service refuses to start:
# this is intended, see docs/operations.md.

# Stage 1: build the default plugins and the service.
# eclipse-temurin:25-jdk-noble (JDK 25.0.5.1+2)
FROM eclipse-temurin:25-jdk-noble@sha256:4b8048a40721206a8880e8cd3a6a699fb3d94be4afb5c8ff587bbd8b303149a1 AS builder

WORKDIR /workspace

# The root settings.gradle.kts includes every module (SDK, Git core, service and the plugins) and Gradle fails at
# configuration time when one of them is missing, so the whole agentos/ tree is copied.
# .dockerignore keeps out build outputs, tests, local secrets and runtime data.
COPY . .

RUN chmod +x gradlew

# Two invocations on purpose: deployPlugins cleans and rebuilds every plugin build, which must not run in the same
# build as the service tasks. It copies the plugin JARs into /workspace/plugins.
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew deployPlugins --no-daemon \
 && ./gradlew :agentos-service:bootJar --no-daemon

# Split the boot JAR into its layers (dependencies, loader, snapshots, application), so that a rebuild that only
# changes the application code reuses the cached dependency layer. The empty layers are created when the JAR
# has no entry for them, so that the COPY instructions below never depend on their presence.
RUN java -Djarmode=tools -jar agentos-service/build/libs/agentos-service.jar \
        extract --layers --launcher --destination /workspace/extracted \
 && for layer in dependencies spring-boot-loader snapshot-dependencies application; do \
        mkdir -p "/workspace/extracted/${layer}"; \
    done

# Stage 2: runtime.
# eclipse-temurin:25-jre-noble (JRE 25.0.5.1+2)
FROM eclipse-temurin:25-jre-noble@sha256:e1f573688f5faf6da5726c0edc3a52bfd8b160f512532ba3aa5a37a79d5c9ffb

# Managed repositories/worktrees and safe cleanup require git, git-lfs and lsof; the file plugin's searchFiles uses
# ripgrep (without it, a slower Java search that does not honour .gitignore); curl is used by the HEALTHCHECK.
RUN apt-get update \
 && apt-get install -y --no-install-recommends git git-lfs lsof ca-certificates ripgrep curl \
 && rm -rf /var/lib/apt/lists/*

# Non-root user with a fixed numeric id, so that volumes keep the same owner from one image build to the next and an
# orchestrator can verify that the container does not run as root. Its home is on the data volume: Git and the
# tools it starts expect a writable HOME, while the code under /app stays read-only.
RUN groupadd --system --gid 10001 agentos \
 && useradd --system --uid 10001 --gid 10001 --home-dir /app/data/home --no-create-home --shell /usr/sbin/nologin agentos

WORKDIR /app

# Writable locations of the service: the plugins directory, the graph database (embedded Neo4j, under
# <data-dir>/neo4j), the Exchange (case documents, internal Git repositories and worktrees) and the home of the
# service user. Created for that user so that a fresh named volume mounted on /app/data inherits its ownership.
RUN mkdir -p /app/plugins /app/data/database /app/data/exchange /app/data/home \
 && chown -R 10001:10001 /app/plugins /app/data

# Layers of the boot JAR (ordered from the least to the most likely to change, for Docker layer caching). They stay
# owned by root and are read-only for the service user: the process that serves requests cannot rewrite its own code.
COPY --from=builder /workspace/extracted/dependencies/ ./
COPY --from=builder /workspace/extracted/spring-boot-loader/ ./
COPY --from=builder /workspace/extracted/snapshot-dependencies/ ./
COPY --from=builder /workspace/extracted/application/ ./

# Default plugins, built by the builder stage. To add plugins, build an image FROM this one that copies their JARs
# into /app/plugins (a bind mount on /app/plugins would hide the default ones).
COPY --from=builder --chown=10001:10001 /workspace/plugins/ /app/plugins/

# AGENTOS_SECURITY_MODE=auth and AGENTOS_SERVER_ADDRESS=0.0.0.0 go together: the `local` security mode only starts on a
# loopback address, so a container can never start in local mode by accident. The paths below replace the defaults
# under ${user.home}, which the service user does not have.
ENV AGENTOS_SECURITY_MODE=auth \
    AGENTOS_SERVER_ADDRESS=0.0.0.0 \
    AGENTOS_PLUGINS_DIR=/app/plugins/ \
    AGENTOS_PERSISTENCE_DATA_DIR=/app/data/database \
    AGENTOS_EXCHANGE_MOUNT_ROOT=/app/data/exchange \
    HOME=/app/data/home \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -XX:InitialRAMPercentage=50.0"

USER 10001:10001

# server.port of application.yml
EXPOSE 8124

# /management/health is outside the gateway identity check (it needs no token). The probe targets the default port
# (server.port of application.yml, base path /management): change it together with the port if you override it.
HEALTHCHECK --interval=30s --timeout=5s --start-period=120s --retries=3 \
    CMD curl --fail --silent --max-time 4 http://localhost:8124/management/health > /dev/null || exit 1

# exec: the JVM is PID 1 and receives SIGTERM directly, so that the embedded graph database shuts down cleanly.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS org.springframework.boot.loader.launch.JarLauncher"]
