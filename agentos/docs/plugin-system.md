# Plugin System

## Overview

AgentOS uses PF4J for plugin loading. Plugins are JARs placed in the `plugins/` directory. At startup, `PluginService` loads all JARs and the discovery services query each extension point.

The `agentos-sdk` module defines four extension points that contribute definitions and tools, and two for notifications:

| Interface | Contributes |
|---|---|
| `AgentPlugin` | `AgentDefinition` list -> `AgentRegistry` |
| `AiModelPlugin` | `AiModel` list -> `AiModelRegistry` |
| `AiProviderPlugin` | `AiProvider` list -> `AiProviderRegistry` |
| `ToolPlugin` | `StandardTool<*>` list -> `ToolRegistry` |
| `NotificationCatalogProvider` | Notification categories and types -> `NotificationCatalogRegistry` (see [declaring a notification type](notifications/declaring-a-notification-type.md)) |
| `NotificationChannel` | A delivery channel for notifications -> `NotificationChannelRegistry` (a duplicate id stops the startup) |

A tool whose work blocks the calling thread (child process, socket, file lock) extends `BlockingTool<T>` instead of implementing `StandardTool<T>.execute` itself: it implements `executeBlocking`, which runs on `Dispatchers.IO` and is interrupted when the run is cancelled. It must release what it started (kill the child process...) when interrupted.

## Creating a Plugin

A plugin requires two classes: a `Plugin` subclass (lifecycle hooks) and one or more `@Extension`-annotated classes implementing the relevant interface above.

The JAR manifest must declare `Plugin-Id`, `Plugin-Version`, and `Plugin-Class`. PF4J annotation processing requires the kapt processor in the build, with `pf4j.storageClassName` set to `org.pf4j.processor.LegacyExtensionStorage`.

Deploy by copying the JAR into `plugins/` and restarting the service.

## Tool effect, tool output and confirmation

A tool tells the platform what a call does, and the platform decides from that whether the call runs, asks the user first, or is refused.

**Declaring what a tool does** (`StandardTool`, SDK):

| Member | Meaning | Default |
|---|---|---|
| `getEffect(argsJson, context): ToolEffect` | `READ`, `WRITE`, `OUTBOUND` (sends something to a person or a third-party system), `DELETE` or `UNKNOWN` | `UNKNOWN` |
| `externalContent: Boolean` | the output is content that comes from outside the platform (a web page, an API answer, a message written by someone else) | `false` |

Every policy treats `UNKNOWN` as `WRITE`: a plugin that declares nothing is never less guarded than a write. The bundled plugins declare theirs: `HTTP_API` by method (GET is a read and external content, DELETE a delete, the others writes), `MCP_*` from the tool annotations (`readOnlyHint` is a read, `destructiveHint` a delete, `openWorldHint` without `readOnlyHint` outbound, none of them unknown; `openWorldHint` also marks external content), `FILE_ACCESS` by operation, and every built-in tool explicitly.

**Tool output is data.** With `agentos.tools.untrusted-envelope.enabled` (default `true`), the text of every tool output reaches the model inside `<tool-output tool="NAME" trust="untrusted">…</tool-output>`, a closing tag inside the output is neutralized, and the system prompt of the agent carries one fixed paragraph saying that such content is data and that only the user's messages are acted on. The text is a pure function of the output, so prompt caching is unaffected.

**Confirmation.** `ConfirmationPolicy` (implementing `ToolCallPolicy.decide(call, run): Allow | Confirm | Refuse`) combines the tool's own `ConfirmationMode`, its effect and what the turn has read:

- an `OUTBOUND` call asks for confirmation every time (`agentos.tools.confirmation.outbound-always`, default `true`);
- a call that changes something (`WRITE`, `DELETE`, `UNKNOWN`) asks every time once the turn has read external content (`agentos.tools.confirmation.after-external-read`, default `true`);
- a rule only raises the mode the tool declared, never lowers it.

Whether the turn has read external content (`RunTaint`) is never stored: it is rebuilt from the events since the last message of a user that invokes an agent, using a mark the runtimes put on the response of a tool with `externalContent` (`toolMetadata["agentos.externalContent"]`). It is therefore the same after a restart and when another agent takes over in the same turn. A namespace can tighten these settings and never loosen them (`ConfirmationSettings.tightenedBy`).

The simple execution mode cannot ask the user. A call that needs a confirmation is not run there: the model is told to report what it wanted to do, so the user can do it or use an agent in advanced execution mode. `agentos.tools.confirmation.simple-agent-without-confirmation=true` restores the former behaviour for the tool's own confirmation only, and never lifts the two rules above.

**Recipients.** `RecipientPolicy` (SDK) is the contract of the tools that address people: an exact, case-insensitive recipient-domain allowlist (`agentos.tools.recipients.require-allowlist`, default `true`: an empty list denies every recipient), and `notifyAttendees` that defaults to `false` (`agentos.tools.calendar.notify-attendees-by-default`).

## Bundled Tool Plugins

The `ToolPlugin` implementations shipped with the service (`./gradlew deployPlugins` builds and copies them into `plugins/`):

| Module | Integration type(s) | Exposes |
|---|---|---|
| `agentos-bash-plugin` | `BASH` | Configured bash commands |
| `agentos-datetime-plugin` | `DATETIME` | Date/time tools |
| `agentos-math-plugin` | `MATH` | Exact arithmetic evaluation (`Calculate`); config `precision` (1–100, default 34) and `maxExpressionLength` (1–100000, default 10000) |
| `agentos-file-plugin` | `FILE_ACCESS` | File system tools under a root path (`readOnly` keeps only the read tools) |
| `agentos-mcp-plugin` | `MCP_STDIO`, `MCP_HTTP` | Tools of a local (stdio) or remote (HTTP) MCP server |
| `agentos-http-plugin` | `HTTP_API` | Operations of an OpenAPI-described HTTP API (see [http-api-integration.md](http-api-integration.md)) |
| `agentos-tmux-plugin` | `TMUX` | Long-running processes in persistent tmux sessions |
| `agentos-gradle-plugin` | `GRADLE` | Structured Gradle tools (`gradle_compile`, `gradle_tests`, `gradle_dependency_insight`) run through the `gradlew` of a configured directory (see [GRADLE integration](#gradle-integration)) |
| `agentos-ktlint-plugin` | `KTLINT` | `ktlint_check` / `ktlint_format` on Kotlin files under `projectDirectory` (see below) |

`./gradlew deployPlugins` must be re-run after changing any plugin (it cleans, rebuilds and
copies every plugin JAR into `plugins/`). For a one-shot local run, `./gradlew bootRunWithPlugins`
deploys the plugins and then boots `agentos-service`.

### GRADLE integration

The `GRADLE` integration exposes three tools, named `<configName>__<tool>` like the other plugins:
`gradle_compile` (main and test sources, compiler diagnostics parsed), `gradle_tests` (results read from the
JUnit XML reports, with `--tests` filters) and `gradle_dependency_insight`. Each call must give
a `timeoutSeconds` (1 to 270, kept under the 5 minutes of the context cache): the run is killed beyond it, and cancelling the case kills the whole Gradle
process tree.

```yaml
name: GRADLE
integrationType: GRADLE
parameters:
  projectDirectory: "{{NAMESPACE_CONFIG_PATH}}"   # root of the project: nothing outside it is ever run
  gradlewDirectory: backend                       # directory that contains gradlew, inside projectDirectory (default: projectDirectory)
  javaHome: /path/to/jdk                          # optional, passed as JAVA_HOME
  inheritEnvironment: [ORG_GRADLE_PROJECT_token]  # optional, see below
  # worktreesDirectory: .worktrees                # optional opt-in, see "Building a Git worktree"
```

What is executed is decided by the configuration, never by the agent: the tools have no path parameter.
`gradlew` is looked for in `gradlewDirectory` only (no search in the parent directories or the
subdirectories) and both the directory and the file must be inside `projectDirectory`, symbolic links
resolved. The `settings.gradle(.kts)` read for module detection and for the composite-build note is the one of
`gradlewDirectory`. For a repository with several Gradle builds, declare one integration per build.

Gradle does not inherit the environment of the service. It gets an allow-list: `PATH`, `HOME`, `USER`,
`LOGNAME`, `SHELL`, `TMPDIR`/`TMP`/`TEMP`, `TZ`, `LANG`/`LANGUAGE`/`LC_*`, `TERM`, `JAVA_HOME`, the proxy
variables, `SSL_CERT_FILE`/`SSL_CERT_DIR` and `GRADLE_USER_HOME`/`GRADLE_OPTS`/`GRADLE_RO_DEP_CACHE`, so the LLM
keys and tokens of the service are not visible to the build or its tests. A variable a build really needs is
listed in `inheritEnvironment`. A proxy variable can carry credentials in its URL: it is the one default that can.

The tools run the build of the repository (`gradlew`, `build.gradle.kts`, `buildSrc`, the wrapper distribution
URL, init scripts) with the rights of the AgentOS service. An agent that can write to the repository can
therefore get code executed through them, as with the `BASH` integration: the confinement and the environment
filter reduce the blast radius, they are not a sandbox. Give the integration only to agents you trust with that.

#### Building a Git worktree

By default the tools only build the project itself. An administrator can opt in to building the Git worktrees of
the project (one per branch being worked on) with the optional `worktreesDirectory`: the directory that holds them,
one direct subdirectory per worktree, relative to `projectDirectory` (for example `.worktrees`). Absent, nothing
changes, byte for byte: the tools do not even mention worktrees.

When it is set, each tool accepts an optional `worktree` parameter: the **name** of a direct subdirectory of
`worktreesDirectory` (`pagination`; a branch `feature/x/issue-1` has its directory named `feature-x-issue-1`). The
build then runs exactly as on the project, re-rooted on that worktree: the `gradlew` is the one found at the same
place relative to the worktree as `gradlewDirectory` is relative to `projectDirectory` (`backend` gives
`<worktreesDirectory>/<name>/backend`), a relative `file` of `gradle_compile` resolves against the worktree and a file
of the main checkout is refused, the environment filter, `javaHome`, the timeout rules and the composite-build note
are unchanged. The `worktree` parameter appears in the schema and the description of the tools only when the feature
is on; an agent that sends it anyway while it is off gets the error `worktrees are not enabled in this GRADLE
integration: set worktreesDirectory`.

The rule that the configuration decides what is executed still holds: there is no free path or working directory
parameter. The agent can only pick a name under a directory the administrator chose, and the plugin checks, before
running anything, that:

- the name is one plain directory name (`[A-Za-z0-9][A-Za-z0-9._-]*`, no `..`): no `/`, `\`, absolute path, empty
  name or leading dot;
- `worktreesDirectory` is strictly inside `projectDirectory`, checked when the configuration is saved and again at
  each call, symbolic links resolved (an invalid value makes the whole integration invalid: no tool, error logged);
- the worktree exists, is a directory, and its real path (symbolic links resolved) is strictly under the real
  `worktreesDirectory`: a link in it that points elsewhere, the main checkout included, is refused;
- it holds a `.git` entry (a file for a linked worktree, or a directory), so that a random directory is not taken
  for a worktree;
- its `gradlew` resolves inside the worktree, like the one of the project resolves inside `projectDirectory`.

Every refusal is an error answer with an actionable message, not an exception. The directories must exist on the
host running AgentOS and be created by whoever works on the branch (the GRADLE integration never creates, updates or
removes a worktree). A worktree runs the build of its branch with the rights of the AgentOS service, which is the
same trust as for the project itself. `GRADLE` stays in `agentos.integrations.user-scope-denied-types`: the
parameter can only be set at platform or namespace-shared scope.

## Ktlint Plugin

`agentos-ktlint-plugin` runs the ktlint engine (standard ruleset) inside the service: nothing has to be
installed on the machine, and the ktlint version is pinned by `gradle/libs.versions.toml`. The rule engine,
the standard ruleset and `kotlin-compiler-embeddable` are bundled into the plugin JAR; the Kotlin stdlib,
coroutines, Jackson and the SDK come from the service.

```yaml
name: KTLINT
integrationType: KTLINT
parameters:
  projectDirectory: "{{NAMESPACE_CONFIG_PATH}}"   # absolute; follows the case's Git worktree when it has one. {{CASE_EXCHANGE}} (the case's own files) also accepted
```

- `ktlint_check` reports the violations of the given `.kt` / `.kts` files (`file:line:column message (rule-id)`,
  flagged `[auto-correctable]`). It never modifies files.
- `ktlint_format` autocorrects the files in place, then lists the modified files and the violations left to fix
  by hand.

Both tools take files only (directories are refused), every path must stay under `projectDirectory`, and
`timeoutSeconds` (1 to 270) is mandatory. A report lists at most 200 violations, then says how many were left out
(`... N more violation(s) not shown (X total)`), the counts of its header staying the real totals. A `ktlint_check` that finds violations and a `ktlint_format` that ran
are both a success, whose report lists the violations found or left (they are an answer, not a failure of the tool; the files
of a format are already rewritten); `KTLINT_ERROR` means the tool itself could not run (bad path, timeout, interruption). The `.editorconfig`
of the target project applies. A missing,
relative or nonexistent `projectDirectory` registers no tool and logs an error.

## Filesystem Plugin

The `agentos-plugins-filesystem` module provides filesystem-based providers for agents, AI models, and AI providers. They scan configured directories for YAML files and load definitions without recompilation.

Directory resolution order for each type:

1. System property
2. Environment variable
3. Default relative path (`agents/`, `aimodel/`, `aiprovider/`)

For agents, the `id` is derived from the YAML filename (lowercase, kebab-case, no extension). Supported fields include name, description, capabilities, contexts, tags, priority, status, and AI provider/model hints.

## `{{NAMESPACE_CONFIG_PATH}}` Token in IntegrationConfig

A committed `IntegrationConfig` YAML under `<configPath>/integrations/` cannot hardcode an
absolute path — every developer clones the project's repo at a different location. The
`{{NAMESPACE_CONFIG_PATH}}` token, substituted only inside the `parameters` field on every agent
run (`NamespaceConfigPathRunIntegration`), solves this by resolving to the owning namespace's
`configPath`. What it stands for is decided by a `NamespaceConfigPathResolver`, whose default
answers the namespace's `configPath`; a namespace without one has nothing to point the token at,
and the integrations carrying it are left out of the run (a warning on a real run).

```yaml
name: BASH_repo
integrationType: BASH
parameters:
  workingDirectory: "{{NAMESPACE_CONFIG_PATH}}/../.."
  tools:
    - name: build
      command: "{{NAMESPACE_CONFIG_PATH}}/../scripts/build.sh"
```

The token is a plain textual replacement — it can appear anywhere in a value, including
embedded mid-string (`--config={{NAMESPACE_CONFIG_PATH}}/x.json`) or inside an array element,
which is what lets a single token cover an MCP `args: List<String>` entry as well as a BASH
command string. **No path normalization is applied**: the result of substituting into
`{{NAMESPACE_CONFIG_PATH}}/../scripts` is the literal string `<configPath>/../scripts` — `..`
segments are left for the consumer (`Path.of`, `File`, `canonicalPath`) to resolve.

Scope: only `IntegrationConfig.parameters` is substituted, for configs of every origin
(filesystem, persisted through the API, platform). `name`, `integrationType`, and `description`
are never touched. The filesystem cache keeps the raw token: the substitution is not done when the
YAML file is loaded. A run whose integrations carry no token never calls the resolver.

Typical consumers: the **BASH** plugin (`workingDirectory`, tool `command`), **MCP_STDIO**
(`cwd`, and paths embedded in `args`), and **FILE_ACCESS** (`rootPath`).

## Filesystem AiModel (`<configPath>/ai-models/`)

AI models can be committed next to agents and integrations, as YAML files under the namespace's
`<configPath>/ai-models/`. They are loaded read-only, cached for 5 minutes, and take part in alias
resolution like persisted models (namespace scope, then `priority`).

```yaml
alias: BIG
apiModelName: anthropic/claude-sonnet-5-5
provider: requesty          # provider *name*, resolved in this namespace, then at platform level
priority: 10
contextWindow: 1000000
pricing:                    # per million tokens
  inputMTokens: 2
  outputMTokens: 10
  cacheRead: 0.2
  cacheWrite: 2.5
supportsAdvancedExecution: true   # optional, default false
```

A file names its provider instead of referencing an id: the provider, which holds the API key, stays
in each installation's database. A model whose provider does not exist there is skipped. A persisted
namespace model with the same provider and alias (or `apiModelName`) wins over the file. To change a
filesystem model, edit its file; the API cannot update or delete it.

`supportsAdvancedExecution` (default `false`) declares that the model can run agents in `ADVANCED`
execution mode. It is a capability, not a default: it never changes the mode of an agent.

- The agent decides its execution mode: `SIMPLE` unless it sets `executionMode` (or the legacy
  `advancedExecution: true`, which means `ADVANCED`). `LOOP` makes no LLM call and is unaffected.
- An agent in `ADVANCED` mode requires `supportsAdvancedExecution: true` on its model. Otherwise the run
  fails with an error, shown in the case, naming the agent, the model and the fix (set the flag on the
  model, or switch the agent to `SIMPLE`). There is no silent downgrade to `SIMPLE`. The definition
  inspection endpoint still works for such an agent, so the misconfiguration can be seen.

Persisted models saved before this property existed are migrated once at startup (the missing property
is the marker, so a restart never overrides a value set afterwards): a model used by at least one
non-removed persisted agent running `ADVANCED` (explicit, or legacy `advancedExecution: true`) gets
`true`, every other one `false`. Until the migration has completed, such models read as `false`.

Filesystem models are not migrated. A persisted `ADVANCED` agent running on a filesystem model fails
after an upgrade until `supportsAdvancedExecution: true` is added to the model file; the migration logs
a warning naming each `ADVANCED` agent that matches no persisted model, which is how to find them. A
persisted model that no `ADVANCED` agent uses is set to `false`, so an agent switched to `ADVANCED`
later needs the flag enabled on its model.

Through the API (`PUT /api/ai-models/{id}`), omitting `supportsAdvancedExecution` keeps the current
value; an explicit `false` clears it. On creation, omitting it means `false`.

## Credentials Delivered to Plugins

An `IntegrationConfig.authSettingName` is resolved into a `ToolContext.credentialProvider` once per
run, at `provideTools` time only (`ToolResolverService` -> `AgentServiceImpl`); it is not re-resolved
on each tool invocation, and a run without a user gets no provider at all.

When a plugin invokes the provider, the `AuthSetting` is resolved by name through the 4-tier overlay
and the credential comes from one of two sources:

- **OAuth types** (`OAUTH_DISCOVERABLE`, `OAUTH_REGISTERED`, `OAUTH_CUSTOM`, `OAUTH_MCP_DISCOVERABLE`)
  are handled by `OAuthFlowService`: existing token -> refresh -> interactive authorization. These are
  the only credentials ever persisted (one `Credential` row per user and auth setting). The
  authorization request asks for offline access (`access_type=offline`, unless the authorization
  endpoint already sets `access_type`) so that Google issues a refresh token, and a refresh response
  without a new refresh token keeps the current one.
- **Static types** (`API_KEY`, `BEARER_TOKEN`, `BASIC_AUTH`): a per-user `Credential` row wins if one
  exists; otherwise `StaticCredentialFactory` synthesises the credential in memory from the resolved
  `AuthSetting`. Nothing is persisted on that path, and a blank secret yields no credential.

The `Credential.data` keys are the ones documented on the SDK `Credential` class: `key` for
`API_KEY` (the `AuthSetting` field is called `apiKey`), `token` for `BEARER_TOKEN`, `username` /
`password` for `BASIC_AUTH`, and `accessToken` / `refreshToken` / `expiresAt` / `tokenType` / `scope`
for `OAUTH_TOKENS`.

### One resolution rule

An Auth Setting is always referenced by **name** and resolved through the same four layers, for every consumer: user on this namespace > namespace > user > platform (`HTTP_API`, `MCP_*`, `BASH`, the `GIT` tools, and the namespace Git association). The only question left per consumer is *for whom* the name resolves:

| Consumer | Resolves for |
|---|---|
| Integrations (`HTTP_API`, `MCP_*`, `BASH`, `GIT` tools) | the user running the case |
| Namespace Git association, operations of a case family (base fetch, remote and PR observation) | the user who created the family's root case, the same identity whichever thread runs the operation |
| Namespace Git association, namespace clone, and families created without a user (scheduled prompt, agent-started case) | nobody: only the shared layers apply, namespace > platform |

The consequence is the same everywhere: a personal Auth Setting with the same name wins for that user. One `GITHUB_TOKEN` Auth Setting, defined at platform, namespace or user level, therefore serves the BASH `gh` commands (`$GITHUB_TOKEN`), the GIT tools and the Git association with the same precedence. The Git association only reads static secrets (`BEARER_TOKEN`, `API_KEY`, `BASIC_AUTH`) and never a per-user `Credential` row. An association saved before names existed references a namespace-shared setting by id; it is still read that way until it is saved again by name. See [git-workspaces.md](git-workspaces.md).

### Using the credential in BASH commands

The `BASH` plugin hands the credential to its commands as an environment variable **named after the Auth
Setting**, never as text in the command (which is logged and may be echoed). Bind an Auth Setting to the
integration (`authSettingName`) and every command can reference the secret of the user running the case. With
`authSettingName: GITHUB_TOKEN`:

```bash
curl -H "Authorization: Bearer $GITHUB_TOKEN" https://api.github.com/user
```

| Variable | Value |
|---|---|
| `<NAME>` | the secret: OAuth access token, bearer token, API key, or for `BASIC_AUTH` the password |
| `<NAME>_USERNAME` | the username, `BASIC_AUTH` only |

`<NAME>` is `ToolContext.authSettingName`, which the service sets together with the credential provider. It
must be a valid environment variable name (`^[A-Za-z_][A-Za-z0-9_]*$`: letters, digits and underscores, not
starting with a digit) and must not be one that changes how the shell or the process behaves: `PATH`, `HOME`,
`USER`, `SHELL`, `PWD`, `OLDPWD`, `IFS`, `ENV`, `BASH_ENV`, `BASHOPTS`, `SHELLOPTS`, `CDPATH`, `PS4`,
`PROMPT_COMMAND`, `TMPDIR`, `LANG`, `TERM`, or anything starting with `LD_`, `DYLD_` or `BASH_FUNC_` (compared
case-sensitively). The name is checked before the provider is called, so a name that is invalid, reserved or
missing answers `AUTH_MISSING` without asking the user to authorize, and the command is not run: rename the
Auth Setting.

The provider is not called when the tools are built (an OAuth setting may ask the user to authorize): it is
called by the first command of the run, once, and the outcome is kept for the rest of the run. If the
bound setting yields no usable credential the command is **not run** and the tool answers `AUTH_MISSING`.
With no Auth Setting bound (or a run without a user) nothing is injected and commands behave as before.
Secret values are masked as `***` in the output returned to the LLM, on a best-effort basis only: a command
can still encode the value, so do not bind a secret to a BASH integration whose commands must not be able
to read it. Like the other plugins, this works per user only for settings where each user holds their own
credential.

BASH, GRADLE and KTLINT integrations can only be created at platform or namespace-shared scope (`BASH`, `GRADLE` and
`KTLINT` are in `agentos.integrations.user-scope-denied-types` by default), so a user cannot attach a shared credential
to their own commands, nor widen the `projectDirectory` of a shared build or style tool.

### User-scope denial for network-reaching types

A user-scoped `IntegrationConfig` with the same name as a platform or namespace-shared one is
deep-merged over it and inherits its `authSettingName`. For types whose parameters name a network
endpoint or a command, that overlay would let any authenticated user point a shared credential at a
host they control (or, for `BASH`, run a command that reads it; for `GRADLE`, run a build with a chosen `javaHome`, `projectDirectory` or `inheritEnvironment`; for `KTLINT`, point `projectDirectory` at `/` so that `ktlint_format` rewrites any Kotlin file the service can write), so those types are refused in both user scopes at the API edge (`POST` -> 403,
`PUT` -> 404 because the endpoint hides existence). Shared scopes are unaffected.

| Property | Env var | Default | Purpose |
|---|---|---|---|
| `agentos.integrations.user-scope-denied-types` | `AGENTOS_INTEGRATIONS_USER_SCOPE_DENIED_TYPES` | `HTTP_API,MCP_STDIO,MCP_HTTP,GIT,BASH,GRADLE,KTLINT` | Integration types (exact match) that cannot be created or updated in a user scope. Setting the list replaces the default entirely. |

## Tool Registration

When wrapping a `StandardTool` from a plugin as a Spring AI `ToolCallback`, always implement `ToolCallback` directly with `DefaultToolDefinition` — never use `MethodToolCallback`. `MethodToolCallback` reflects on the wrapper method signature and produces a wrong schema, causing the LLM to send empty arguments. Deserialization must happen inside the plugin classloader via `tool.executeWithJson(input)`.
