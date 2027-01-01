# AgentOS

## What is it?

**AgentOS** = AI agent orchestration system built with Spring Boot + Spring AI + Kotlin.

Designed to be reused via Docker in products like Whoz (staffing solution).

## Architecture

```
REST API (Controllers)
    ↓
Orchestrator + Spring AI (OpenAI, Anthropic, vLLM)
    ↓
Plugins + Tools (Kotlin code or YAML)
```

## Key Concepts

### Agent Registry

Agent discovery based on contexts, capabilities, priorities, tags.

### Orchestrator

Multi-turn conversation management:

1. Generates an **intention** (what the agent wants to do)
2. Selects the appropriate **tool**
3. Generates **parameters**
4. Executes and records the **result**

### Plugin System

- **Code-Based**: Agents in Kotlin (type-safe)
- **Filesystem**: Agents in YAML (hot reload)

## Quick Start

```bash
# With built-in agents
./gradlew bootRun

# With YAML plugin
./run-filesystem.sh
```

API: `http://localhost:8080`

## Create a YAML Agent

```yaml
# agents/my-agent.yaml
name: My Agent
description: What the agent does
capabilities: [ capability-1 ]
contexts: [ GENERAL ]
tags: [ custom ]
priority: 8
```

Reload: `curl -X POST http://localhost:8080/api/plugins/filesystem-agents/reload`

## Create a Kotlin Plugin

```kotlin
@Extension
class MyPlugin : AgentPlugin() {
    override fun getAgents(): List<Agent> = listOf(
        Agent(
            id = "my-agent",
            name = "My Agent",
            capabilities = listOf("custom"),
            requiredContext = listOf(ContextType.GENERAL),
            priority = 8
        )
    )
}
```

## Persistence (WZ-28667)

AgentOS uses **file-system persistence by default**. Data survives restarts.

```
data/                                  # AGENTOS_PERSISTENCE_DATA_DIR (default: data/)
  cases/<projectId>/<caseId>.json
  case-events/<caseId>/<eventId>.json
  namespaces/all/<namespaceId>.json

data/exchange/                         # AGENTOS_EXCHANGE_MOUNT_ROOT (default: data/exchange/), see docs/file-exchange.md
  <namespaceId>/cases/<YYYY>/<MM>/<DD>/<caseId>/   # case-scoped file exchange (read/write)
  <namespaceId>/shared/                            # namespace-shared file exchange (read; read/write for namespace admins)
```

To switch to **in-memory** mode (data lost on restart):

```bash
# env var
export AGENTOS_PERSISTENCE_MODE=in-memory

# or application.yml
agentos.persistence.mode: in-memory
```

## Spring AI Configuration

```yaml
spring:
  ai:
    openai:
      api-key: ${OPENAI_API_KEY}
    anthropic:
      api-key: ${ANTHROPIC_API_KEY}
```

## Docker

The service image is built from `agentos-service/Dockerfile` (build context: this `agentos/` directory) and runs as
user `10001`, on port `8124`, with the default plugins in `/app/plugins`. It starts in `auth` mode only and needs
`AGENTOS_SECURITY_GATEWAY_TOKEN`. Running, health, backup and restore: [docs/operations.md](docs/operations.md).

```bash
docker build -f agentos-service/Dockerfile -t agentos-service:latest .
```

## Whoz Integration

AgentOS can be deployed as an independent service in Whoz for:

- **Smart consultant assignment** (skills/availability matching)
- **Schedule optimization** (maximize utilization)
- **Skills analysis** (identify gaps)
- **Automated reporting** (report generation)

Via Docker Compose:

```yaml
services:
  agentos:
    image: agentos:latest
    environment:
      - WHOZ_API_URL=http://whoz-app:8080/api
```

Custom Whoz plugins written in Kotlin to access business data.

## CI / CD

### Validation (Pull Requests)

Every PR against `master` triggers `.github/workflows/validate.yml`, which:

1. Runs `lint` and `test` on all **affected** TypeScript projects
2. Builds and tests all **affected** JVM projects (tagged `platform:jvm` — covers sdk, service, and plugins)
3. Checks the OpenAPI spec is up to date

JDK 25 (Temurin) and Gradle cache are pre-configured in the workflow.

### Release (Push to `master`)

Every push to `master` triggers `.github/workflows/release.yml`, which:

1. Determines if a release is needed (conventional commits: `feat`, `fix`, `BREAKING CHANGE`)
2. Runs `nx release` — bumps versions, generates changelog, tags, and pushes
3. Publishes all JVM artifacts to [GitHub Packages](https://github.com/orgs/whoz-oss/packages) in parallel

### Published Artifacts

All artifacts are published to GitHub Packages under the `whoz-oss.agentos` group:

| Artifact | Description | Version key in `libs.versions.toml` |
|---|---|---|
| `agentos-sdk` | Plugin SDK — interfaces and extension points | `agentosSdk` |
| `agentos-service` | Spring Boot orchestration service (bootJar) | `agentosService` |
| `agentos-datetime-plugin` | Date/time tools plugin | `agentosService` |
| `agentos-math-plugin` | Math calculation tools plugin | `agentosService` |
| `agentos-file-plugin` | File system tools plugin | `agentosService` |
| `agentos-bash-plugin` | Bash command tools plugin | `agentosService` |
| `agentos-tmux-plugin` | Tmux session management plugin | `agentosService` |

The `agentosSdk` and `agentosService` version keys in `agentos/gradle/libs.versions.toml` are
both updated automatically by `scripts/release.ts` on every Nx release. To add a new versioned
Gradle artifact, append its TOML key to the `tomlVersionKeys` array in that script.

### Consuming Artifacts

Add the GitHub Packages Maven repository to your Gradle project:

```kotlin
repositories {
    maven {
        url = uri("https://maven.pkg.github.com/whoz-oss/coday")
        credentials {
            username = System.getenv("GITHUB_ACTOR")
            password = System.getenv("GITHUB_TOKEN")
        }
    }
}
```

## Logging & correlation

Every log line produced during a case run carries SLF4J MDC correlation keys, defined in
`io.whozoss.agentos.logging.LogContext`:

| Key | Set by | Scope |
|---|---|---|
| `caseId`, `namespaceId` | `CaseRuntime.run` | the whole turn, sub-cases included (each has its own runtime) |
| `agentName`, `userId` | `CaseServiceImpl.runAgent` | one agent execution |
| (all of the above) | `AgentSimple` tool callbacks | re-applied on Spring AI / Reactor threads |

The context travels with coroutines (`kotlinx-coroutines-slf4j` `MDCContext`), so it survives
dispatcher hops. Code that starts a new coroutine scope or runs on a foreign thread must carry it
explicitly (`LogContext.mdcContext(...)`, `withLogContext`, `withMdc`).

- **Console** (default profile): `... [case=<caseId> ns=<namespaceId> agent=<agentName> user=<userId>] - message`;
  the bracket block is omitted on lines logged outside a case run.
- **Docker** profile: JSON via the Logstash encoder; MDC keys are top-level fields, ready to filter on.
- **Levels**: `logging.level.io.whozoss.agentos` is INFO by default, in every profile. In docker, set
  `LOGGING_LEVEL_IO_WHOZOSS_AGENTOS` (`LOGGING_LEVEL_IO_BIZNET_AGENTOS` is still read as a fallback).
- **`debug` profile**: sets `io.whozoss.agentos` to DEBUG and also logs Spring AI prompts/completions and
  HTTP traffic. Local debugging only.
- **Rule**: tool arguments, tool outputs, prompts and secrets are never logged above TRACE.

### Sensitive data in logs

1. **Content stays at TRACE.** Tool arguments and outputs, prompts, the text of user and assistant messages
   (and anything derived from them, such as a generated case title) and secrets are never logged above TRACE.
   At INFO/DEBUG log an id, a length or a count, not the text.
2. **Users are identified by their UUID** (`user.id`), never by email, `externalId`, username or
   `preferred_username`. Where no UUID exists yet (identity resolution in `AuthSecurityService`), log which
   header or claim was used, not its value.
3. **Controllers log at DEBUG.** A per-request line (polled endpoints such as `/api/namespaces`, SSE connections,
   case actions) is DEBUG. INFO is kept for rare, operator-relevant events: permission changes
   (`NamespacePermissionEndpoints`, case members, guest invitation), user creation by a super-admin, namespace
   Git association, credential reset, filesystem cache clear.
4. **A class that holds a secret overrides `toString()`** and prints `***` for it, so that an accidental
   `"$entity"` in a log cannot leak it. Data class equality, `copy` and serialization are unaffected. Examples:
   the `AuthSetting` subtypes, `Credential` (keys only), `AiProvider`, `IntegrationConfig` (parameter keys only),
   `GitCredentials.UsernamePassword`.
5. **No generated credentials at startup.** `MethodSecurityConfig` declares an empty `UserDetailsService`, so Spring
   Boot does not create its default user nor print its generated password. `MethodSecurityIntegrationSpec` asserts
   it, and that HTTP Basic opens nothing while the identity of `AgentOsAuthenticationFilter` still does.

### Log volume

1. **An expected, handled failure is one line, without stack trace.** A client that left (broken pipe on an SSE
   stream), a saturated SSE buffer, an unreachable Git remote, an agent YAML that does not parse: say what happened
   and to what, at WARN (or DEBUG if nothing is to be done), and keep the stack trace at DEBUG. A full stack trace is
   for a failure nobody expected.
2. **A recurring condition is reported once, not on each pass.** Pollers and caches run the same code every few
   seconds: report the change of state. `GitWorkspaceStatusService` warns when a workspace status becomes
   unavailable and says when it is back; `FilesystemYamlCache` reports a bad file once per version of the file and
   per day, so that each day's log still says the file is skipped.
3. **Nothing per request or per poll above DEBUG**, including in the Node proxy (`apps/server`), which logs no
   proxied request at all.
4. **The default profile is INFO.** It is also the profile of the local Coday install
   (`<configDir>/logs/agentos-<day>.log`, one file per day, kept 30 days); PF4J and Spring AI stay at INFO. Use the
   `debug` profile or a `logging.level.*` override to investigate.
5. **Startup is a summary, not an inventory.** One INFO line per subsystem (schema ensured, tool registry with its
   plugins); each constraint, index, repository or plugin registration is DEBUG.
6. **An agent turn costs a few INFO lines**: the status changes, `Running agent` / `Loaded N tool(s)` /
   `Agent finished`. Per-integration tool resolution, exchange grants and MCP connections are DEBUG.
7. **Library noise is dropped message by message, never by logger.** `KnownNoiseTurboFilter` lists each repeated
   library message (logger and message start) with its reason; every other line of those loggers still goes
   through. A whole logger may be lowered only if it writes nothing else, and never one that relays a diagnosis
   (the MCP SDK relays the stderr of MCP servers: `StdioMcpConnection` takes it over, see rule 8). The same filter
   drops, at every level, the library lines that print content of an external server (`CONTENT_LEAKS`).
8. **Above DEBUG, never log content produced by the LLM, a tool, an external server or a shell command, text typed by
   a user, a filesystem path, a URL path or query string, a config value or a secret, nor business identifiers of
   external systems (e.g. a Whoz `entityId`).** A filesystem path holds the OS user name, and a URL path or query
   carries identifiers and credentials. Log metadata instead: tool name, attempt number, length, error type, our own
   ids (`caseId`, `namespaceId`). The content stays available at TRACE (or DEBUG where it already is) and is visible to
   the user in the case. In practice:
   - the message of an exception can carry content (Jackson quotes values, an MCP or HTTP client echoes a URL):
     above DEBUG never pass the throwable, because `logger.error(e) { ... }` prints it with the messages of its whole
     cause chain. In the service **and in the plugins** use `logger.warnSafe(e, detail) { message }` / `errorSafe` /
     `infoSafe` (`io.whozoss.agentos.sdk.logging`, one implementation in the SDK; the service import
     `io.whozoss.agentos.logging` adds the HTTP status of a provider error and takes a nullable `e`): at WARN / ERROR /
     INFO they log the message plus the exception class, its root
     cause class and the first frame of our code, and at DEBUG the message, the `detail`, the exception message and the
     full throwable. Without an exception (`warnSafe(detail = { reason }) { ... }`) the `detail` still reaches DEBUG
     only. `Throwable.classWithRoot()` gives the class part alone, for a message built for the user. A list or a long
     text put in a DEBUG line is bounded: `forLog()` (count and the first 10 items), `cutForLog()` (500 characters);
   - **a guard test enforces it**: `LogRuleGuardSpec` fails on a throwable passed to `logger.info(`, `logger.warn(` or
     `logger.error(` in `agentos-service/src/main` and in the modules it lists (`COVERED_MODULES`: `agentos-git` and the
     bash, file, gradle, ktlint, http and mcp plugins; add a module there when it is converted, and any new plugin from the
     start). Every throwable above DEBUG goes through the *Safe helpers, with no exception and no escape comment (a
     `// safe:` comment excuses nothing);
   - a failure that must be explained to the user carries two texts, not one: the user-facing one may hold the
     content, the log-facing one is metadata only (`LoopRunOutcome.Aborted(reason, logReason)`; the stderr tail of an
     MCP server goes in the exception shown to the user, never in a log line, see `StderrTail`);
   - a URL above DEBUG is logged through `urlForLog()` (`io.whozoss.agentos.sdk.logging`, the one rule of every module):
     scheme, host and port, then the path, query and fragment with every letter and digit masked as `x` (the length and
     the shape stay visible, the content does not), userinfo dropped, never raw. The path can name a tenant or an
     account, and userinfo, query and fragment carry credentials (`McpServerConfig.label` uses it).
     A path template (`/tickets/{id}`) is the one thing allowed beyond that, as `HTTP_API` logs it;
   - a class that holds a secret or content overrides `toString()` (rule 4), because `"$config"` is the usual leak;
   - a shell command is LLM-built and may carry a token: its length, not its text (`BashCommandExecutor`).

## Detailed Documentation

- **Full architecture**: [docs/architecture.md](docs/architecture.md)
- **File exchange** (storage layout, configuration, REST API, agent tools): [docs/file-exchange.md](docs/file-exchange.md)

---

**Stack**: Spring Boot 3.5 + Spring AI + Kotlin + PF4J
