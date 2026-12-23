# Optional Docker provider

Build `build/libs/docker.jar` with `pnpm nx run environment-docker-plugin:jar` (JDK 25, no daemon required). The JAR belongs to the Environment Manager, not AgentOS. Neither host needs a provider-specific launch script.

## Local deployment

Use `pnpm nx run web:environments` on a trusted workstation with Docker Compose v2 and a local Unix socket. Provide a private `environments/local/catalogue.yml` with a stable profile for each service. In `providers.docker`, use `helper-image: ${ENV_HELPER_IMAGE}` and map each profile under `images` to an immutable local `sha256:` image ID. The local launcher resolves the helper ID from Alpine, pulling the helper only if missing. Each profile in `manager.catalogue` requires `port`, `readiness-path`, `http-base-path` and `options.user` (non-root numeric uid:gid). Optional provider options include `volume-path`, `memory-mb`, `cpus` and `[environment.KEY]`.

See the [local quick start](../README.md#local-quick-start) for authorization. Keep `environments/local/installation-id` stable for storage reuse. The Manager has privileged socket access; do not expose its control API. `environments:stop` stops the local Compose services but leaves workloads and volumes intact. Management commands operate on the current Docker context; select the correct local context before using them.

## Integration tests

`pnpm nx run environment-docker-plugin:provider-test` requires `ENV_TEST_CATALOGUE` (absolute path to a dedicated test catalogue) and `ENV_TEST_PROFILE`. Use cached local images, synthetic data, a writable volume and an activity probe. These tests are not part of the default suite.
