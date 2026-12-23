# File Exchange

A per-case and per-namespace file store that both users (via REST) and agents (via file tools)
can read and write, scoped by the existing Case / Namespace permissions.

## Storage Layout

All exchange files live under a single mount root, partitioned by namespace and scope. Case files
are **date-sharded** by the case creation date (UTC) to keep per-directory fan-out bounded:

```
<mountRoot>/<namespaceId>/cases/<YYYY>/<MM>/<DD>/<caseId>/...   # case-scoped (read/write)
<mountRoot>/<namespaceId>/shared/...                           # namespace-shared (read; write for namespace maintainers and admins)
<mountRoot>/<namespaceId>/projects/<projectId>/shared/...      # project-shared (read for project members; write for non-guest members)
```

The shard date is the case's immutable `created` timestamp (carried on `CaseRuntime.caseCreatedAt`),
so the REST path and the agent tool path always resolve to the same directory.

## Configuration

Storage and user-facing limits, bound from the `agentos.exchange` prefix (Spring relaxed binding):

| Property | Env var | Default | Purpose |
|---|---|---|---|
| `agentos.exchange.mount-root` | `AGENTOS_EXCHANGE_MOUNT_ROOT` | `data/exchange/` | Root directory for all exchange files. Relative paths resolve against the JVM working directory. |
| `agentos.exchange.allowed-upload-extensions` | `AGENTOS_EXCHANGE_ALLOWED_UPLOAD_EXTENSIONS` | text / doc / data / image / code set | Extensions allowed for user uploads (lowercase, no dot; empty = allow any). A disallowed type is rejected with 400. |
| `agentos.exchange.read-max-size-bytes` | `AGENTOS_EXCHANGE_READ_MAX_SIZE_BYTES` | `104857600` (100 MB) | Max size the read/download endpoints load into memory (larger is rejected with 422). Also caps the agent read tools on the same directories, in whole megabytes with a floor of 1. |
| `agentos.exchange.extract.max-entries` | `AGENTOS_EXCHANGE_EXTRACT_MAX_ENTRIES` | `10000` | Most entries a zip archive may hold to be extracted (more is rejected with 422). |
| `agentos.exchange.extract.max-total-size-bytes` | `AGENTOS_EXCHANGE_EXTRACT_MAX_TOTAL_SIZE_BYTES` | `524288000` (500 MB) | Most bytes an extraction may write, counted as they are written (more is rejected with 422). |
| `agentos.exchange.extract.max-depth` | `AGENTOS_EXCHANGE_EXTRACT_MAX_DEPTH` | `20` | Deepest folder an extraction may create, in path segments (matches the depth the recursive manifest walks). |

Upload size limits are global Spring multipart settings (they also bound plugin-jar uploads),
raised from Spring's 1 MB default:

| Property | Env var | Default | Purpose |
|---|---|---|---|
| `spring.servlet.multipart.max-file-size` | `AGENTOS_MULTIPART_MAX_FILE_SIZE` | `25MB` | Max size of a single uploaded file. |
| `spring.servlet.multipart.max-request-size` | `AGENTOS_MULTIPART_MAX_REQUEST_SIZE` | `30MB` | Max size of the whole multipart request. |

The multipart pair uses explicit `${ENV_VAR:default}` placeholders because it lives under the
`spring.*` namespace; the `agentos.*` keys rely on Spring relaxed binding alone. Both follow the
`AGENTOS_*` prefix convention.

Agent-facing tool policy, bound from the `agentos.exchange.tools` prefix. **One set of values is
shared by both scopes**: an agent sees the same limits whether a file sits in the case or the
namespace exchange. The plugin's three other keys are absent by design — `rootPath` and `readOnly`
are computed per run, and `readMaxSizeMb` derives from `agentos.exchange.read-max-size-bytes` so the
agent read cap can never drift from the one the REST path enforces.

| Property | Env var | Default | Purpose |
|---|---|---|---|
| `agentos.exchange.tools.case-enabled-by-default` | `AGENTOS_EXCHANGE_TOOLS_CASE_ENABLED_BY_DEFAULT` | `true` | Grants `CASE_FILE_EXCHANGE` to every agent that does not mention it. |
| `agentos.exchange.tools.namespace-enabled-by-default` | `AGENTOS_EXCHANGE_TOOLS_NAMESPACE_ENABLED_BY_DEFAULT` | `true` | Same for `NAMESPACE_FILE_EXCHANGE`; the invoking user must also hold Namespace `READ`, and write follows Namespace `MAINTAIN`. |
| `agentos.exchange.tools.extra-deny-patterns` | `AGENTOS_EXCHANGE_TOOLS_EXTRA_DENY_PATTERNS` | empty | Extra patterns blocked on top of the built-in sensitive-file list (additive only). Matched against file names only, see below. |
| `agentos.exchange.tools.image-max-dimension` | `AGENTOS_EXCHANGE_TOOLS_IMAGE_MAX_DIMENSION` | `1024` | Longest edge (px) of images `readAsImage` / `readDocument` send to the LLM. |
| `agentos.exchange.tools.image-jpeg-quality` | `AGENTOS_EXCHANGE_TOOLS_IMAGE_JPEG_QUALITY` | `0.80` | JPEG re-encoding quality, clamped to `[0, 1]`. |
| `agentos.exchange.tools.image-max-source-pixels` | `AGENTOS_EXCHANGE_TOOLS_IMAGE_MAX_SOURCE_PIXELS` | `50000000` | Decode-bomb guard. |
| `agentos.exchange.tools.image-pass-through-max-bytes` | `AGENTOS_EXCHANGE_TOOLS_IMAGE_PASS_THROUGH_MAX_BYTES` | `1048576` | Small originals already fitting the max dimension are sent untouched. |
| `agentos.exchange.tools.document-max-output-chars` | `AGENTOS_EXCHANGE_TOOLS_DOCUMENT_MAX_OUTPUT_CHARS` | `100000` | Markdown budget per `readDocument` call. |
| `agentos.exchange.tools.document-max-attached-images` | `AGENTOS_EXCHANGE_TOOLS_DOCUMENT_MAX_ATTACHED_IMAGES` | `10` | Max embedded pictures attached per call. |
| `agentos.exchange.tools.document-max-table-columns` | `AGENTOS_EXCHANGE_TOOLS_DOCUMENT_MAX_TABLE_COLUMNS` | `64` | Columns dropped beyond this when rendering a `.docx` table. |
| `agentos.exchange.tools.document-max-cell-chars` | `AGENTOS_EXCHANGE_TOOLS_DOCUMENT_MAX_CELL_CHARS` | `5000` | A longer table cell is truncated. |

`extra-deny-patterns` matches the **final path segment only** (the file or directory name), never
the full relative path, and supports only `*suffix`, `prefix*`, `*contains*` and exact names (the
file-plugin's `matchesPattern`, applied by `BoundaryPathResolver` to the resolved name). A
path-shaped pattern such as `secrets/*` therefore matches nothing, and a prefix pattern such as
`internal-*` denies the directory entry `internal-reports` while leaving
`internal-reports/summary.md` readable through its direct path. To fence off content, use name
patterns that hold at every depth, like `*.bak` or `*confidential*`.

These reach the file plugin as the `provideTools` configuration node: the SDK and the plugins carry
no Spring dependency, so `ExchangeToolGrantService` is what turns the bound properties into that
node. The defaults duplicate the plugin's own constants — a plugin jar predating one of these keys
simply ignores it and falls back to its compiled default, so tuning a value without redeploying the
plugin has no visible effect.

## REST API

The controller is standalone (no class-level `@RequestMapping`), so the case and namespace routes
sit under their owning resource:

| Method and path | Scope | Gated on |
|---|---|---|
| `GET /api/cases/{caseId}/files/manifest` | case | Case `READ` |
| `GET /api/cases/{caseId}/files/content?path=` | case | Case `READ` |
| `GET /api/cases/{caseId}/files/download?path=` | case | Case `READ` |
| `POST /api/cases/{caseId}/files?path=` (multipart `file`) | case | Case `WRITE` |
| `DELETE /api/cases/{caseId}/files?path=` | case | Case `WRITE` |
| `POST /api/cases/{caseId}/folders` (JSON `{ path }`) | case | Case `WRITE` |
| `POST /api/cases/{caseId}/files/move` (JSON `{ from, to }`) | case | Case `WRITE` |
| `POST /api/cases/{caseId}/files/extract` (JSON `{ path }`) | case | Case `WRITE` |
| `GET /api/cases/{caseId}/folders/summary?path=` | case | Case `READ` |
| `DELETE /api/cases/{caseId}/folders?path=` | case | Case `WRITE` |
| `GET /api/namespaces/{namespaceId}/files/manifest` | namespace | Namespace `READ` |
| `GET /api/namespaces/{namespaceId}/files/content?path=` | namespace | Namespace `READ` |
| `GET /api/namespaces/{namespaceId}/files/download?path=` | namespace | Namespace `READ` |
| `POST /api/namespaces/{namespaceId}/files?path=` (multipart `file`) | namespace | Namespace `MAINTAIN` |
| `PUT /api/namespaces/{namespaceId}/files/content` (JSON) | namespace | Namespace `MAINTAIN` |
| `DELETE /api/namespaces/{namespaceId}/files?path=` | namespace | Namespace `MAINTAIN` |
| `POST /api/namespaces/{namespaceId}/folders` (JSON `{ path }`) | namespace | Namespace `MAINTAIN` |
| `POST /api/namespaces/{namespaceId}/files/move` (JSON `{ from, to }`) | namespace | Namespace `MAINTAIN` |
| `POST /api/namespaces/{namespaceId}/files/extract` (JSON `{ path }`) | namespace | Namespace `MAINTAIN` |
| `GET /api/namespaces/{namespaceId}/folders/summary?path=` | namespace | Namespace `READ` |
| `DELETE /api/namespaces/{namespaceId}/folders?path=` | namespace | Namespace `MAINTAIN` |
| `GET /api/projects/{projectId}/files/manifest`, `.../files/directory`, `.../files/content?path=`, `.../files/download?path=`, `.../folders/summary?path=` | project | Project `READ` (404 otherwise) |
| `POST /api/projects/{projectId}/files?path=`, `PUT .../files/content`, `DELETE .../files?path=`, `POST .../folders`, `POST .../files/move`, `DELETE .../folders?path=` | project | Project `READ`, then the right to contribute (403 for a guest) |
| `POST /api/exchange/file-moves/preview`, `POST /api/exchange/file-moves` (JSON `{ source, target }`) | namespace to project, project to project | see [projects.md](projects.md) |

The manifest reports the caller's capability: `NONE`, `READ`, or `READ_WRITE`. The write rule is per
scope and lives in `ExchangeCapabilityService`, shared by the REST endpoints, the manifest and the agent
file tools: a case needs Case `WRITE`; the namespace's shared files need Namespace `MAINTAIN`, which a
namespace Maintainer, a namespace Admin and a super-admin hold. Plain members are read-only. Namespace
`WRITE` (admin only) is not the namespace file rule: it is what the `{{NAMESPACE_EXCHANGE}}` token asks for.
Downloads emit a plain `filename="..."` for ASCII names and
add RFC 5987 `filename*=UTF-8''...` only for non-ASCII names.

`GET .../files/directory`, `GET .../files/content` and `GET .../files/download` accept an optional
`archive` query parameter: the path of a `.zip` file of the scope, whose content is then read in place
(see [Archives](#archives)). No write route accepts it.

### File manager routes

The Files drawer organises files with a handful of routes that sit **outside** the `ExchangeApi` SDK
interface (adding an abstract method to an interface that Feign consumers implement would break them at
startup). They exist for both scopes and follow the same gates as the existing writes:

| Route | What it does | Errors |
|---|---|---|
| `POST .../files?path=<dir>` | Uploads into the folder `path` (the scope root when blank). The folder must exist and is never created on the way. | 400 bad name / type / not a folder, 404 folder missing, 409 name exists |
| `POST .../folders` | Creates one folder. Its parent must exist. | 400 bad name or reserved, 404 parent missing, 409 name exists |
| `POST .../files/move` | Moves or renames a file or a folder (a rename is a move to the same parent). The destination's parent must exist. | 400 root / inside itself / link / protected entries / bad name, 404 source or parent missing, 409 destination exists |
| `GET .../folders/summary?path=` | Counts what a folder holds (`files`, `directories`, the folder itself excluded), for the confirmation before a delete. Changes nothing. | 400 not a folder / root / protected entries, 404 missing or hidden |
| `DELETE .../folders?path=` | Deletes a folder and everything in it, answering `Deleted N items`. | 400 not a folder / root / protected entries (nothing deleted), 404 missing |
| `POST .../files/extract` | Extracts the zip archive `path` into a folder named after it (without `.zip`), next to it, and answers that folder. The archive is kept. | 400 not a zip / corrupt / unsafe or conflicting entry names, 404 archive missing, 409 the folder exists, 422 extraction limit exceeded |

Every case has its **own** exchange directory, whether its family is equipped with a Git worktree or not,
and whatever the case hierarchy is: a sub-case never sees its parent's files, and no file access depends on
the state of a worktree or takes a family lock. The worktree of an equipped family is a separate directory
(see [git-workspaces.md](git-workspaces.md)); only a family equipped before worktrees were moved out of the
exchange still has one inside its root case's exchange, as `repo/`.

## Agent Tools

Case, project and namespace exchange are exposed as **built-in integration types** (`ExchangeIntegrationTypes`):

| Type | Scope | Access |
|---|---|---|
| `CASE_FILE_EXCHANGE` | current case | read / write |
| `PROJECT_FILE_EXCHANGE` | files of the project of the current case, tool prefix `project-exchange__` | only in a project case; requires the invoking user to read the project; read / write when they can contribute to it (not a guest). Platform default `agentos.exchange.tools.project-enabled-by-default` (`AGENTOS_EXCHANGE_TOOLS_PROJECT_ENABLED_BY_DEFAULT`, `true`) |
| `NAMESPACE_FILE_EXCHANGE` | namespace shared | requires the invoking user to hold Namespace `READ`; read / write when they hold Namespace `MAINTAIN` (maintainer or admin) |

### Memory files

`MEMORY.md` at the root of the namespace files and of the project files is the **memory** of the namespace and of the
project. An empty one is created with every namespace and project (and for the existing ones at startup, by a background
job that only creates what is missing), and its content is put in the system prompt of every agent run, whether or not the
agent holds a file integration: the namespace memory for every case of the namespace, the project memory for a case of a
project. A user reads each memory only if they read its files (Namespace `READ`, Project `READ`), so a project guest gets the
project memory and never the namespace one. It is read at every run, cut at `agentos.memory.max-chars`, and an empty,
missing or unreadable one adds nothing. See [projects.md](projects.md#memory).

| Property | Env variable | Default | |
|---|---|---|---|
| `agentos.memory.max-chars` | `AGENTOS_MEMORY_MAX_CHARS` | `20000` | most characters of one memory given to a run |
| `agentos.memory.provision-files` | `AGENTOS_MEMORY_PROVISION_FILES` | `true` | create the empty files (new and, at startup, existing); off writes nothing |

They appear in `GET /api/integration-types` with `builtIn = true`, but only when the `FILE_ACCESS`
plugin is loaded. Enablement is per agent, through the agent's `integrations` map (no persisted
boolean flags), with a platform-level fallback for an agent that says nothing:

| `integrations` entry | Result |
|---|---|
| key absent | the platform default (`agentos.exchange.tools.*-enabled-by-default`, on by default) decides; when on, every tool is granted |
| `CASE_FILE_EXCHANGE:` (null) | granted, every tool |
| `CASE_FILE_EXCHANGE: [readFile, listFiles]` | granted, restricted to those names (bare or `case-exchange__readFile`) |
| `CASE_FILE_EXCHANGE: []` | **opt-out** — nothing granted, and no scope directory is created |

The empty list is a genuine opt-out rather than an empty allow-list. `ToolResolverService.isToolAllowed`
would already reject every tool, but the grant creates the scope directory *before* that filter runs,
so the decision short-circuits earlier in `ExchangeToolGrantService.resolveCaseGrant` /
`resolveNamespaceGrant`. Resolution also short-circuits when the `FILE_ACCESS` plugin is not loaded:
no grant, hence no permission query and no directory (`grantTools` re-checks the plugin as defence in
depth).

The namespace scope carries one more gate. However the grant arises (platform default or the agent's
own declaration), it stands only when the invoking user holds Namespace `READ`, and a run without an
identified user is denied outright (fail-closed): the agent reads the shared files on behalf of a
user, so no user means no access. One visible consequence: the definition-preview endpoint
(`getDefinition` with `withUserOverlay=false`) resolves no user and therefore does not report the
namespace exchange tools.

The default agent `Coday`, created in each personal namespace (a namespace-scoped agent), declares both
built-in types in its own `integrations` map, so it reaches the shared folder of a personal namespace (the
files folder picked in the first-run wizard, stored as `sharedExchangePath`). Both are on by default for
every agent anyway; the explicit declaration is what keeps `Coday`'s access when an operator turns
`namespace-enabled-by-default` (or the case one) off. An existing `Coday` is never rewritten; one that
predates the declaration is covered by the platform default while it is on, and needs
`NAMESPACE_FILE_EXCHANGE` added through the UI or the API otherwise.

The three states are what the agent form in `agentos-ui` renders, per built-in type: *Platform
default*, *Enabled*, *Disabled*. "Platform default" is a state the user can see and keep, not a
synonym for off — that is what stops an agent nobody ever configured from being silently switched off
the first time someone saves an unrelated change on a default-on instance. To label which way it
resolves, `GET /api/integration-types` publishes `enabledByDefault` on each descriptor.

A persisted per-tool allowlist survives the form too: when the stored value is a non-empty tool list
and the user leaves the row on *Enabled*, the original list is written back unchanged rather than
silently widened to "all tools", and the restriction is surfaced as read-only text under the row (the
form edits enablement, not the list).

Per-run tools are settled by `AgentServiceImpl.resolveCaseScope` and `resolveNamespaceScope`, then
built by `grantExchangeTools`. Those keep what only they know (the run's `caseId`, the invoking
user's Namespace `READ` and `MAINTAIN` rights) and delegate the decision,
the plugin configuration and the `ToolResolverService.isToolAllowed` filtering to
`ExchangeToolGrantService`. The platform default is a decision local to that service and never a
mutation of `AgentConfig.integrations`, which would otherwise leak into the persisted config, the
YAML export and the peer descriptions the redirect tool puts in every agent's prompt. The YAML export
in turn round-trips the agent's own choice in both directions: a built-in key mapped to null
(enabled, all tools) and one mapped to `[]` (opt-out) are both preserved, so exporting and
re-importing an agent keeps its exchange stance. Granted tool names follow `<configName>__<tool>`
(for example `case-exchange__editFiles`).

### File operations

The file-plugin tools exist once per granted scope, named `<configName>__<tool>`. The scope-bound tools
work inside **one** scope; `exchange__transferFile` is the only way to go from one scope to the other.

| Tool | Scope | What it does | Available when |
|---|---|---|---|
| `listFiles`, `readFile`, `readAsImage`, `readDocument`, `readSpreadsheet`, `searchFiles` | each granted scope | Read: list, read text, look at an image, read a document or a spreadsheet, search | the scope is granted |
| `editFiles` | each granted scope | Writes or patches **text** files | the scope is writable |
| `moveFile` | each granted scope | Moves or renames a file or folder, binary-safe. A refusal (destination exists, source missing, protected path) is an error result | the scope is writable |
| `copyFile` | each granted scope | Copies one file to a new path of the same scope, **byte for byte** (images, PDFs, any binary). Create-only, no directory copy | the scope is writable |
| `remove` | each granted scope | Removes a file | the scope is writable |
| `embedImages` | each granted scope | Makes an HTML file self-contained: every `src` pointing by relative path to an image of the scope becomes a `data:` URI. Writes in place, or to `output`. Without `output` the file is rewritten in place and the change cannot be undone: pass `output` to keep the original | the scope is writable |
| `exchange__transferFile` | case <-> namespace | Copies (default) or moves one file between the two scopes, byte for byte, create-only | both scopes are granted and at least one is writable; the destination scope must be writable, and for a move the source scope must also leave a way to remove (`moveFile` or `remove` in the allowlist) |

"Writable" folds the invoking user's right (Case `WRITE`, Namespace `MAINTAIN`) and the agent's own tool
allowlist, the same rule as the `## File scopes` block. Every refusal is an explicit tool error with an
`errorType` (`DESTINATION_EXISTS`, `NOT_FOUND`, `ACCESS_DENIED`, `SCOPE_READ_ONLY`, `INVALID_INPUT`...); no
message carries an absolute server path. The sensitive-file deny-list, the reserved entries (`.git`) and the
path containment apply to every operation above, `exchange__transferFile` included.
`exchange__transferFile` is built per run by the service, not by the plugin (a plugin instance only knows one
root), and is never registered globally. Transfers between arbitrary `FILE_ACCESS` integrations (project
folders) are not covered.

### Images in HTML

To put an image into an HTML report, the agent copies it next to the page (`copyFile`, or
`exchange__transferFile` from the other scope) and references it by relative path: that works once the page
is downloaded. The Files preview shows an HTML file in a sandboxed `srcdoc` iframe that cannot load relative
resources, so the agent then runs `embedImages` on the page: the images become `data:` URIs and the preview
shows them. Only `src` attributes pointing to image files (png, jpg, gif, webp, svg, bmp, ico, up to 5 MB each
and 20 MB in total) are embedded; CSS `url(...)`, `srcset` and non-image files are left untouched. The tool's
report never repeats a `src` in full: an existing `data:` URI is only counted (`already embedded`), any other
reference is cut to 120 characters, and at most 50 references are listed.

### Telling the two scopes apart

An agent granted **both** scopes sees two sets of file tools whose names differ only by their prefix
and whose descriptions, produced by the same file-plugin tool classes, are identical. Nothing else in
the prompt says what a case or a namespace is, so the only thing arbitrating between them is the
model's bias towards the first matching tool of its list — which is how files shared by a whole
namespace get rewritten by a run that only meant to produce its own.

`ExchangeScopeGuidance` closes that with two carriers:

| Carrier | Where it lands | Why |
|---|---|---|
| `buildBlock` | a `## File scopes` block in the agent's instructions | the advanced intention prompt explicitly orders the model to reason from `<instructions>`, and prose can afford to say what a case and a namespace are |
| `CASE_TOOL_GUIDANCE` / `NAMESPACE_TOOL_GUIDANCE` | appended to the description of every write tool (`editFiles`, `moveFile`, `remove`, `copyFile`, `embedImages`) | restates the decision where the choice is actually made |

Both carriers are written **only when both scopes are granted**, which with both platform defaults on is
now the usual case for an agent run by a user holding Namespace `READ`: one file surface cannot be confused
with another, so a single-scope agent pays neither the tokens nor the risk of being told about a
scope it does not have, and its write tools keep the file-plugin's own descriptions byte for byte
— and with them the provider's cached prompt prefix, which a changed description would invalidate
once. That is why both scopes are decided before either is granted. The block also follows the
invoking user's rights: a namespace member without Namespace `MAINTAIN` is told the namespace scope is
read-only rather than offered it as a write target.

Only the write tools carry the per-tool sentence. Providers cap a tool description (OpenAI rejects
one past 1024 characters) and `readSpreadsheet`, `readDocument` and `readAsImage` are already close
enough to that ceiling that appending to them would break a run on those providers; the read side is
covered by the instructions block instead. The sentences are constants for the same reason the
redirect guideline is sorted: tool definitions sit in the provider's cached prompt prefix, so a text
varying per run would miss that cache on every turn.

The service passes the sentence to the plugin as the `scopeGuidance` key of the plugin config, and
writes the key only when it has one. Nothing about the key is specific to the exchange: it is part
of the published FILE_ACCESS config schema, so an agent holding several ordinary file integrations
can be told which is which the same way. The sentences below are the exchange's own use of it. The
plugin reads the key only when it holds a string: an explicit JSON null, which is what a config form
sends for a cleared optional field, would otherwise reach three descriptions as the text `null`.

## Pointing an integration at an exchange

An integration that runs commands or opens files names its directory as a fixed absolute path:
`workingDirectory` for BASH and TMUX, `cwd` for MCP_STDIO, `rootPath` for a FILE_ACCESS. None of
them has any notion of a case, so a command configured once runs in the same directory for every
case of the namespace — which is how an agent ends up editing the files of its own case and building
somewhere else entirely.

Two tokens, resolved per run by `ExchangePathRunIntegration`, let an operator name an exchange
instead of a path, anywhere in an integration's parameters:

| Token | Resolves to | Available |
|---|---|---|
| `{{CASE_EXCHANGE}}` | the running case's own exchange directory, for its files | only within a run (a definition preview has no case). The invoking user already holds Case `WRITE` on the case to have reached this point |
| `{{NAMESPACE_EXCHANGE}}` | the namespace's shared directory | only for a user who holds Namespace `WRITE` (admin or super-admin); a Maintainer gets no token |

```yaml
# BASH, working on the case's own files
workingDirectory: "{{CASE_EXCHANGE}}"
```

They are the upper-case spelling of the `case-exchange` / `namespace-exchange` tool prefixes on
purpose: `{{CASE_EXCHANGE}}` designates exactly the directory the agent's own `case-exchange__*`
tools are rooted at. They name an exchange and say nothing about Git: the worktree of an equipped case
is **not** in its exchange.

An integration that must run **in the code** (the build, the scripts, a `gh` that needs the checkout) uses
`{{NAMESPACE_CONFIG_PATH}}` instead ([plugin-system.md](plugin-system.md)):

```yaml
# BASH, running in the code: the main clone without a worktree, the case worktree with one
workingDirectory: "{{NAMESPACE_CONFIG_PATH}}"
```

It is resolved for each run, to the namespace `configPath` or, for a case whose family has a ready worktree
that the user may write (Case `WRITE` on the root case), to the same location inside that worktree. When the
worktree cannot serve it (not ready, directory missing, permission refused), the integration is left out of the
run: it is never pointed at the main clone instead.

Substitution is textual and positional, so a token also works mid-string (`cd
{{CASE_EXCHANGE}}/notes && ls`) and inside nested objects and arrays. Resolution is skipped
entirely when no integration config of the namespace carries a token, since resolving the case one
costs a read of the case. The granularity is the namespace, not the agent:
a customizer is handed every effective config before anything is filtered by what the agent
declares, so one token-carrying config makes every agent resolution of that namespace pay the scan
of those parameters and one token resolution.

Each token asks for a permission at least as strict as the agent's own file tools on the same
directory, because a directory handed to a shell is a write surface. `{{CASE_EXCHANGE}}`: the run's
own directory needs no gate, since the invoking user holds Case `WRITE` on that case to have reached
this point, and no other case's directory is ever handed out.
`{{NAMESPACE_EXCHANGE}}`: Namespace `WRITE`, which is stricter than the Namespace `READ` that gets
the namespace file tools granted and than the Namespace `MAINTAIN` that makes them writable: a Maintainer
edits the shared files through the file tools and the REST endpoints, but a shell has no read-only mode and
no per-tool allowlist, so the token stays an administration right. `ExchangePathRunIntegration` asks the
permission service for Namespace `WRITE` directly and never goes through `ExchangeCapabilityService.canWrite`
(whose namespace threshold is `MAINTAIN`): do not "simplify" it back. An integration carrying the token is
dropped, and logged, for a Maintainer or a Member, so a Maintainer cannot test it.

**A token that cannot be resolved removes its integration from the run** — no tool and no
exception. The drop is logged at `warn` on a real run, naming the integration and the token, and the
reason it could not be resolved at `debug`: this runs over every integration config of the
namespace, and also where there is no run at all (a definition preview, an agent listing), so both
would otherwise be noisy about an integration nobody asked for. Only the integration that carries
the token is affected, every other one reaches the run untouched.

A resolved token names a directory that exists: it is created if it does not yet, and a creation
that fails drops the integration like any other unresolvable token.

The alternative, substituting nothing and letting the plugin reading the parameter refuse it, is
what this mechanism did at first, and it only works on BASH: `BashConfigParser` requires an absolute
path, but TMUX passes the literal to `tmux new-session -c` and
[discards the failure](../agentos-tmux-plugin/src/main/kotlin/io/whozoss/agentos/plugins/tmux/TmuxTool.kt),
so the command lands in whatever session already holds that name; FILE_ACCESS turns the literal into
a *relative* path and roots its tools under the service's working directory; MCP_STDIO puts it in
its connection pool key. Each of those runs or writes somewhere nobody looks, and quietly. Deciding
in the customizer costs no per-plugin knowledge, which is the whole reason this is a token rather
than a rebinding of each plugin's own parameter names.

A token that cannot be resolved for another reason (no live case, a user without Namespace `WRITE`) is the same
unresolvable token. The case exchange does not depend on a Git workspace, so a worktree still being prepared never
makes it unresolvable; that only concerns `{{NAMESPACE_CONFIG_PATH}}`, whose drop for an unusable worktree follows
the same rule and never aborts the resolution of every agent of the namespace.

This shares the `{{TOKEN}}` spelling and the lifecycle of `{{NAMESPACE_CONFIG_PATH}}`
([plugin-system.md](plugin-system.md)): both are resolved on every run, for configs of every
origin, each by its own customizer.

### Environment tokens

The exchange tokens name directories that exist per case. A value that belongs to the *deployment* — where
the Factory is, a default path — is a different need, served by **environment tokens**, resolved per run by
`EnvironmentTokenRunIntegration` in the same places (any text of an integration's parameters, nested
objects and arrays included):

```yaml
# HTTP_API pointing at the Factory of whatever instance it runs on
baseUrl: "{{FACTORY_URL}}"
```

`{{FACTORY_URL}}` is declared by default, and takes the value of the `FACTORY_URL` environment variable.
The Coday launcher sets it to the managed Factory (`http://127.0.0.1:<factory port>`) unless one is already
defined or the managed Factory is disabled (`CODAY_NO_FACTORY=1`). For the namespace's shared directory,
there is nothing to declare: `{{NAMESPACE_EXCHANGE}}` above already is it.

An operator declares more under `agentos.integrations.environment-tokens`, each key `NAME` giving the token
`{{NAME}}` the value it is bound to:

```yaml
agentos:
  integrations:
    environment-tokens:
      "[FACTORY_URL]": ${FACTORY_URL:}
      "[NAMESPACE_PATH]": ${SOME_ENV:/default/path}
```

or, without a file, with the environment variable `AGENTOS_INTEGRATIONS_ENVIRONMENT_TOKENS_<NAME>` (for
example `AGENTOS_INTEGRATIONS_ENVIRONMENT_TOKENS_NAMESPACE_PATH=/data/ns`). In YAML the bracket notation
is what keeps the name as written; without it Spring lower-cases the key and splits it on its underscores.

- **It is an allowlist, on purpose.** Only declared tokens are resolved, never an arbitrary Spring
  property or environment variable. Integration parameters are written by namespace admins, and by users
  for some types: `{{ANY_PROPERTY}}` would let them copy `AGENTOS_ENCRYPTION_KEY` or a provider key into a
  URL or a command they control. Declare values, not secrets.
- Names are `[A-Z][A-Z0-9_]*`. Other names, and the reserved `CASE_EXCHANGE`, `NAMESPACE_EXCHANGE` and
  `NAMESPACE_CONFIG_PATH`, are ignored with a warning at startup.
- An undeclared `{{SOMETHING}}` is plain text and left as written.
- **A declared token with no value removes its integration from the run**, like an unresolvable exchange
  token: the environment variable is not set, and a literal `{{FACTORY_URL}}` would make a plugin call or
  run somewhere nobody looks. Logged at `warn` on a real run, at `debug` otherwise; the other integrations
  are untouched.

## Safety

- **Create-only writes**: written straight to the target with an atomic create-new open. A concurrent
  writer loses the create-new race with a conflict, never a silent overwrite.
- **Path containment**: the resolved path must stay within the scope root. Traversal (`../`) and
  symlink escapes are rejected.
- **No phantom directories**: reads and deletes on a never-written scope return 404 without
  materializing empty shard directories. The agent path is the exception, twice over. Granting a
  scope creates its directory, because the file plugin canonicalizes `rootPath` at construction, so
  turning `case-enabled-by-default` on materializes a case exchange directory for every case a
  granted agent runs in. Resolving a token creates it too: `ProcessBuilder.directory` fails on a
  missing directory, so an integration pointed at a case that has never been written would answer an
  `IOException` on every command, and an agent can carry the token without holding the matching
  scope. An agent that opts out with `[]` and carries no token creates nothing.
- **Upload allow-list**: user uploads are restricted to a configurable set of file extensions
  (`agentos.exchange.allowed-upload-extensions`); a disallowed type is rejected with 400.
- **Names are one plain segment**: an uploaded file name, a new folder and the last segment of a move
  destination must not be blank, `.` or `..`, hold `/`, `\` or a NUL, exceed 255 characters, or be a
  reserved name (`.git`, any case). The error message never echoes an absolute server path.
- **Rename never overwrites**: a move is create-only. An existing destination is a 409 and both entries are
  left as they were; a case-only rename of the same entry on a case-insensitive filesystem is not a conflict.
  No parent folder is created on the way.
- **Move and delete check everything before changing anything**: a folder that holds a reserved entry at any
  depth is refused (400), and so is a folder to move that holds a symbolic link (this service cannot reuse the
  file tools' link projection, so it refuses rather than relocates: fail-closed). A folder to delete is walked
  first and only then removed, so a refusal never leaves it half deleted. Links inside a deleted folder are
  removed as links and never followed, so the target of a link pointing outside the scope is untouched.
- **`{{NAMESPACE_EXCHANGE}}` asks for Namespace `WRITE` (rationale: see the token section above), and what it
  hands over is unguarded**: past that one check nothing else applies — the integration runs as the service
  user, the deny-list does not cover it, and the per-tool allowlist says nothing about a shell command. The
  token adds no capability, the namespace directory having one fixed path per namespace that the same
  integration could always be handed verbatim, but it makes that path easy enough to write that it must stay
  a deliberate choice.
- **MCP_STDIO is reachable but unadvised**: `cwd` accepts the tokens like any other parameter, and
  `McpConfigHash` includes `cwd` in the connection pool key, so one child process is spawned and
  pooled per case with nothing bounding the count. Point an MCP server at a case directory only if
  you have sized that.

## Related

- Built-in integrations and tool resolution: [plugin-system.md](plugin-system.md)
- Persistence roots and the `data/` layout: [../AGENTOS.md](../AGENTOS.md)

## Archives

A `.zip` can be uploaded like any other file (`zip` is in the default upload allow-list). Passing its path as
`archive` to the directory, content and download routes reads it **in place**: `path` is then relative to the
archive root, and so are the paths in the listing. An archive is read-only by construction, since no write
route takes `archive`. The routes keep their shapes, and the `ExchangeApi` SDK contract is unchanged.

- Entry names are decoded as UTF-8, with a CP437 fallback for old archivers. Folders the zip does not name are
  synthesized. `__MACOSX` and `.DS_Store` are hidden, and so is any entry whose name is unsafe (absolute, `..`,
  reserved such as `.git`).
- An entry is read through the read cap on its *decompressed* size, never its declared size (a decompression
  bomb answers 422). A nested archive is a plain file: it is not browsable.
- `POST .../files/extract` unpacks the archive into a sibling folder named after it. The whole archive is
  validated first, then written to a hidden staging folder renamed in one step, so a refusal or a failure
  leaves nothing behind, and an existing folder is never touched (409). Limits: `agentos.exchange.extract.*`.
- Every entry is written as a regular file or a folder. A symbolic link of the archive becomes a small regular
  file holding the link text: no link is ever created or followed.

## Directory browsing

The Files drawer browses one directory level at a time. Both case and namespace scopes expose
`GET .../files/directory?path=&page=0&size=200`, with directories first and an explicit `hasMore`
flag. The server caps pages at 500 entries. Existing manifest endpoints remain recursive for
consumers that need the full list, including **Download all**.

Opening the next page keeps previous entries visible. Background refreshes preserve the current
folder and loaded pages; a missing subfolder returns to the authorized root, while revoked scope
access remains hidden. Download-all captures the starting scope so navigation cannot redirect an
in-flight download to a different case.

Git metadata is inaccessible through Exchange REST endpoints and agent file tools, including
case-insensitive `.git` paths and symbolic-link aliases. Ordinary dotfiles remain available.
Directory listings skip symlinks, and file-tool deny patterns apply to every path segment below
the scope root. This protection does not require a Git integration or change the existing scope
roots and authorization model.
