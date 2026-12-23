# Personal HTTP environments (experimental)

AgentOS and the Environment Manager are independent PF4J hosts. Neither the Manager nor the Gateway is required to run ordinary AgentOS integrations. No infrastructure provider is installed or selected by default. The [optional Docker reference provider](environment-docker-plugin/README.md) is a separate build, not a dependency of the services or their tests.

## Gradle and IntelliJ

Use JDK 25 and reload the `environments` Gradle project. If it is not already linked, link `environments/settings.gradle.kts` once, not the individual modules. The composite includes the SDK, shared contract, both services and the optional provider. Each included build also works independently and uses `environments/gradle/libs.versions.toml`.

From the repository root, run `./environments/gradlew -p environments projects` to list builds or `./environments/gradlew -p environments build` to check and assemble them. This builds the provider JAR without installing it or contacting a daemon. External provider integration tests remain opt-in.

## Local quick start

From a checkout with the normal Coday development prerequisites installed, `pnpm nx run web:local` runs AgentOS without infrastructure. For the optional signed pilot use **`pnpm nx run web:environments`** instead. It builds the local application and plugins, starts the optional local Compose distribution when authorized, then launches the same web stack. To use a separately deployed provider, set `AGENTOS_ENV_GATEWAY` to its trusted HTTPS origin and provision the corresponding verification key on its Manager; the launcher skips local deployment. No manual exports are needed once your provider and catalogue are configured. Do not run both commands concurrently.

1. Supply your provider catalogue and reviewed API specification. Create the namespace integrations described below and grant only the HTTP integration to the agent. Without a policy the web stack starts without environment access.
2. Authorize one binding with `pnpm nx run web:environments --grant=namespace-uuid,integration,profile,agent`, substituting your real values. Repeat to add another integration. Subsequent launches use `pnpm nx run web:environments`.
3. Check `pnpm nx run environments:status` and `pnpm nx run environments:logs`. `Ctrl+C` stops the web stack; `pnpm nx run environments:stop` separately stops the Manager and Gateway, not personal workloads.

The standard local pilot reuses `~/.coday-environments/{agentos.key,agentos.key.pub,policy.conf}`; a custom local root uses its own `environments/` directory. Never distribute these files, local catalogues or installation IDs. To revoke a grant remove its line and restart AgentOS. Invalid policies reject the entire file with a line number; no legacy fallback. Missing keys, bad policies or a failed provider launch do not prevent ordinary AgentOS use. Restart after repairs. An existing private profile still requires its own image, catalogue and API definition. Only the explicit local environment target deploys the reference distribution. Its single operator catalogue is `environments/local/catalogue.yml`.

## Provider authors

`environment-sdk` is a standalone Gradle build. From the repository root run `./environments/gradlew -p environments :environment-sdk:publishToMavenLocal` or include it directly in your provider's settings:

```kotlin
System.getenv("ENVIRONMENT_SDK_PATH")?.let { includeBuild(it) }
```

Use JDK 25, `compileOnly("whoz-oss.environments:environment-sdk:1.0.0")` and `compileOnly("org.pf4j:pf4j:3.13.0")`. Implement `EnvironmentProviderFactory` with `@Extension`. Generate `META-INF/extensions.idx` with PF4J KAPT or supply the index yourself. Set `Plugin-Id`, `Plugin-Class` and `Plugin-Version` in the manifest. Name the JAR `<id>.jar`. The host supplies Kotlin, PF4J, the SDK and Jackson 2; package other dependencies separately within the plugin. See `environment-manager-service/test-provider` for an in-memory **test-only** example. It is not on the application classpath.

`ProviderContext` supplies the installation ID and catalogue. The factory receives flat string settings under `providers.<id>`; each profile also exposes opaque `options`. Providers validate these settings. Reject ownership conflicts, reconcile existing resources, preserve persistent state on stop and propagate inventory failures. Probes must not start stopped instances. Resolve a private origin for the exact same key and isolate owners. The provider is trusted code with Manager privileges, not a sandbox. Install only reviewed JARs in a read-only directory. The Manager loads only the selected JAR at startup; restart after changing it. A missing provider, wrong ID or ambiguous factory prevents startup.

## Installing a third-party provider

The deployment contract is a trusted JAR, not a shell script. For example, to use a third-party Kubernetes implementation with `Plugin-Id: kubernetes`, install `kubernetes.jar` in `/opt/environments/plugins`, set `manager.backend: kubernetes` in the catalogue below and supply the settings, service account and network permissions required by that provider. Restart the Manager. No change to AgentOS or the Gateway is required if the catalogue profile and gateway endpoint stay the same. A Kubernetes implementation is not included.

The Manager selects one backend per process. The provider must supply an HTTP(S) origin reachable from the Gateway (for example an internal service DNS name), isolate owners, and implement inventory, readiness and stop. The Gateway accepts no credentials, path, query or fragment in the origin. An existing provider's persistent data is not migrated automatically. The local Compose deployment is not required for third-party providers.

## Running the Manager

```yaml
manager:
  installation: 00000000-0000-0000-0000-000000000001 # replace once, keep stable
  backend: my-provider
  plugins-directory: /opt/environments/plugins
  max-running: 16
  max-per-user: 4
  catalogue:
    example:
      port: 8080
      readiness-path: /status
      http-base-path: /
      idle-when-null: currentTask
      idle-minutes: 30
      stop-grace-seconds: 30
      options: {}
```

Build `./environments/gradlew -p environments :environment-manager-service:bootJar` and start `java -jar environments/environment-manager-service/build/libs/environment-manager-service.jar --spring.config.additional-location=file:/absolute/path/catalogue.yml`. `MANAGER_PLUGINSDIRECTORY` overrides the plugin path. The diagnostic service binds to 127.0.0.1:7701 by default. `/health` tests startup. Protected routes deny access without a verifier. Keep the control API private and separate from the Gateway entrypoint.

`pnpm nx run environments:test` runs the Manager and Gateway suites including a real PF4J fixture without an external runtime. Providers supply a JAR only. No deployment script is discovered or executed. To run optional, trusted provider contract tests pass `-PproviderTests` and `-PproviderPlugins` directories to the Manager `providerTest` task; tag tests `provider`.

## AgentOS configuration

The local web target builds and deploys the plugins. For standalone development use `(cd agentos && ./gradlew deployPlugins)`. `agentos-environment-plugin` contributes the ENVIRONMENT descriptor and resolves a profile, not agent tools. `agentos-http-plugin` consumes the binding. Create the following as **two separate namespace configurations**:

```yaml
name: PERSONAL_APP
integrationType: ENVIRONMENT
parameters: {profile: example}
```

```yaml
name: APP_HTTP
integrationType: HTTP_API
environmentName: PERSONAL_APP
parameters:
  spec: {file: /absolute/path/reviewed-openapi.yaml}
  allowMutations: false
```

Grant only `APP_HTTP` to the agent. No `baseUrl`, Auth Setting, user overlay or automatic grant. Several consumers can share the same profile. The service checks the namespace, agent, integration, case and user before issuing short-lived signed read grants. No fallback to direct HTTP on a broken reference. A profile authorizes its entire exposed subtree: restrict it to safe APIs and keep the existing HTTP URL policy in force.

For the local signed pilot, keep an Ed25519 private key outside the workspace (`AGENTOS_ENV_SIGNING_FILE`). The local web launcher creates the pair on first use and supplies only the public key to the Manager. Set `AGENTOS_ENV_POLICY_FILE` to a trusted absolute file with one exact `namespace-uuid|integration-name|profile|agent-name` per line. Restart AgentOS after policy changes. Without a policy file, the legacy `AGENTOS_ENV_NAMESPACE`, `AGENTOS_ENV_INTEGRATION`, `AGENTOS_ENV_PROFILE` and `AGENTOS_ENV_AGENT` tuple remains supported. The default gateway is `http://127.0.0.1:7700`; override `AGENTOS_ENV_GATEWAY` with a trusted HTTPS origin.

## Personal workspace execution (experimental)

Only an `ExecutionConsumer` can receive a `WorkspaceExecutor`. Its normal local factory is never used for a bound integration. HTTP remains the default for existing ENVIRONMENT definitions and four-field grants. Execution requires a separate explicit authorization, a namespace-owned binding, and an EXECUTION profile on the Manager. The selector filters by declared capability; the Manager independently enforces its catalogue. No Auth Setting, auto-grant, user overlay or host path is supported. One command per workspace; concurrent jobs can be rejected. Other plugins such as Git and File Access are not yet consumers.

For local Docker, choose a trusted Linux image with `/bin/bash` and GNU `/usr/bin/timeout`, no declared volumes or secrets (e.g. a reviewed Debian slim image). Pull it yourself and obtain the full local ID using `docker image inspect --format '{{.Id}}' debian:bookworm-slim`. Merge these entries into the existing `environments/local/catalogue.yml` without replacing any HTTP profiles:

```yaml
providers:
  docker:
    images:
      sandbox: 'sha256:REPLACE_WITH_FULL_IMAGE_ID'
manager:
  catalogue:
    sandbox:
      capability: EXECUTION
      timeout-seconds: 60
      options:
        user: '1000:1000'
        volume-path: /workspace
        memory-mb: '256'
        cpus: '1'
```

Keep `providers.docker.helper-image: ${ENV_HELPER_IMAGE}`. Start with `pnpm nx run web:environments --grant=namespace-uuid,BASH_SANDBOX,sandbox,Operator,EXECUTION` using the real UUID and exact agent name. This appends `namespace-uuid|BASH_SANDBOX|sandbox|Operator|EXECUTION` once. Rebuild all three hosts and plugins together. In namespace integrations create two separate records:

```yaml
name: PERSONAL_SANDBOX
integrationType: ENVIRONMENT
parameters: {profile: sandbox, capability: EXECUTION}
---
name: BASH_SANDBOX
integrationType: BASH
environmentName: PERSONAL_SANDBOX
parameters:
  workingDirectory: /workspace
  tools:
    - {name: location, description: Show the workspace, command: 'pwd; id -u'}
    - {name: writeMarker, description: Save a test marker, command: 'echo persisted > marker'}
    - {name: readMarker, description: Read the test marker, command: 'cat marker'}
```

Grant just BASH_SANDBOX to the test agent. Expect `/workspace`, UID 1000, a marker visible across calls for the same profile, user and namespace but absent for another user. Remove the execution grant and restart to check denial. Existing read grants cannot execute commands. Prefer fixed tools: `PARAMETERS` is shell substitution, not an argument sanitizer.

The Docker implementation creates a new non-root, network-disabled container per operation with a read-only root and persistent per-owner volume. No long-running shell, host bind mount, host variables or socket in the job. Maximum 60 seconds, 32 KiB per output stream. Cancellation interrupts the client but a dispatched job can continue until its deadline. No automatic retries: on network failure the execution outcome may be unknown. Replay tracking is in memory and resets on Manager restart. Storage is not quota-managed; a crash can leave a stopped container requiring operator cleanup. This is not a hardened isolation boundary for hostile code. Use a dedicated test machine with synthetic data. The opt-in `environment-docker-plugin:provider-test` accepts `ENV_TEST_PROFILE=sandbox` with an absolute `ENV_TEST_CATALOGUE`, and exercises isolation, persistence and timeout with disposable owner IDs.

## Operational limits

One Manager per installation. Reservations and locks are process-local. Capacity includes running and pending starts; stopped storage is not counted. A failed inventory prevents admissions. Idle stop requires a positive interval and an explicit null in a successful JSON activity probe; unknown activity never authorizes stop. Recovery grants a fresh idle interval. Do not enable automatic stop unless probes cover all background work. The signed pilot requires a read-only catalogue. Gateway leases cover response streaming; renewals can fail after token expiry (120 seconds). A new HTTP operation receives a fresh grant. Local loopback and processes sharing an OS account are not security boundaries. Do not give pilot agents host command or key-file access. Use synthetic data only.
