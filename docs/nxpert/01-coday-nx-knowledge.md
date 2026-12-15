# Coday Nx Workspace Knowledge

## Workspace Overview

- **Polyglot monorepo**: Angular frontends (`apps/client`, `apps/factory-cockpit`), Node.js launcher and proxy server
  (`apps/server`, `apps/web`), Electron desktop app (`apps/desktop`), Angular and desktop libs (`libs/`),
  Kotlin/Gradle sub-workspaces (`agentos/`, `factory/`)
- **Package manager**: pnpm with centralized version catalog in `pnpm-workspace.yaml` —
  dep version changes go there, not in individual `package.json`
- **`defaultBase` branch**: `master` — affects all `nx affected` commands and CI
- **TUI disabled** in `nx.json`; local filesystem cache only
- **Daemon**: enabled (`useDaemonProcess: true`)

## Inferred vs Explicit Targets

Some targets are **not declared in `project.json`** — they are inferred by plugins registered
in `nx.json`. For example, `test` is inferred by `@nx/jest/plugin` on any project that has a
`jest.config.*`, and `lint` is inferred by `@nx/eslint/plugin`.

**Always use `nx_project_details` to see the full effective target list for any project** —
do not assume from `project.json` alone.

As a general orientation: `test` and `lint` are typically inferred; `build` and special targets
like `check-openapi-spec`, `bootRun`, `generate-client` are explicitly declared in `project.json`.

## JVM Sub-workspaces (`agentos/` and `factory/`)

Both `agentos/` and `factory/` are independent Gradle multi-project builds integrated into Nx via
`nx:run-commands`. Publishable projects carry a platform-scoped tag:
- AgentOS projects: `platform:jvm-agentos` — use `nx show projects --projects="tag:platform:jvm-agentos"`
- Factory projects: `platform:jvm-factory` — use `nx show projects --projects="tag:platform:jvm-factory"`

`agentos-plugins-filesystem` is a legacy project — it has no `platform:jvm-agentos` tag and is not published.

Nx integration is handled by **local plugins** at `tools/plugins/gradle-plugins/`
(not `@nx/gradle`). Two handlers are registered: `src/agentos-gradle.ts` globs
`agentos/*/build.gradle.kts`; `src/factory-gradle.ts` globs `factory/*/build.gradle.kts`.
Both only activate for projects that already have a `project.json`.

Key patterns:
- All Gradle targets set `"cwd": "agentos"` in options
- Gradle global inputs: `agentos/gradle.properties`, `agentos/settings.gradle.kts`
- `agentos-service` depends on `agentos-sdk:build` before its own build
- `agentos-service:regenerate` is the full OpenAPI pipeline: `generate-openapi-spec` → `generate-client`

## TypeScript Library Architecture

A few TypeScript libs under `libs/`, imported as `@whoz-oss/*`: `agentos-ui`, `agentos-dataflow`, `design-system`,
`agentos-api-client` (generated from the AgentOS OpenAPI spec). `libs/desktop-core` serves the Electron app.

## Tag & Module Boundary Conventions

Two-dimension tag system: `scope:<domain>` + `type:<layer>`

**Scopes**: `libs`, `agentos`, `agentos-dataflow`, `design-system`
**Types**: `core`, `model`, `integration`, `ui`, `api-client`, `utils`, `app`, `tool`
**JVM**: additionally tagged `platform:jvm-agentos` (AgentOS) or `platform:jvm-factory` (Factory) + `scope:service` / `scope:sdk` / `scope:plugin`

Boundary rules enforced in root `eslint.config.js`:
- `scope:design-system` → only `type:model`, `type:utils`
- `scope:agentos-dataflow` → only `type:model`, `type:utils`, `type:api-client`
- `scope:agentos` (UI) → `scope:design-system`, `scope:agentos-dataflow`, `type:api-client`, `type:model`, `type:utils`
- All other coday libs → no restriction (open)

## CI Architecture

Two GitHub Actions workflows in `.github/workflows/`:
- **`validate.yml`**: PR validation — runs `nx affected --target="lint,test"`, builds the affected `platform:npm` packages, + `check-openapi-spec`.
  JVM projects are handled separately: affected names are resolved via
  `nx show projects --affected --projects="tag:platform:jvm-agentos"` and
  `nx show projects --affected --projects="tag:platform:jvm-factory"` independently,
  then `nx run-many` is called with explicit names (tag filter can't be forwarded to
  Gradle executors directly).
- **`release.yml`**: Push to master — 4 jobs:
  1. `release` — runs `nx release` (version bump, changelog, GitHub release, npm publish for `platform:npm` projects)
  2. `upload-agentos-jars` — builds AgentOS JARs and uploads them to the GitHub Release
  3. `compute-agentos-projects` / `compute-factory-projects` — resolve `tag:platform:jvm-agentos` and `tag:platform:jvm-factory` projects in parallel
  4. `publish-agentos-artifacts` / `publish-factory-artifacts` — independent matrix jobs per platform, publish each JVM project to GitHub Packages

  The desktop `.pkg` job was removed. `desktop` and `desktop-twin` no longer carry `platform:npm`, so they are not part of `nx release`.

## Release System

Uses `nx release` with conventional commits. Tag pattern: `release/{version}`.
- **npm projects** selected via `tag:platform:npm` in `nx.json` release config
- **AgentOS JVM projects** selected via `tag:platform:jvm-agentos` — `agentos-plugins-filesystem` explicitly does NOT carry this tag (legacy, not published)
- **Factory JVM projects** selected via `tag:platform:jvm-factory`
- Adding a new publishable project only requires the right `platform:*` tag — no CI config changes needed

## Cache Debugging Checklist

1. Use `nx_project_details` with `select: "targets.<name>"` to inspect declared inputs/outputs
2. Missing `outputs` = no file restoration from cache
3. For inferred targets (`test`, `lint`), the effective config merges `nx.json` `targetDefaults`
   with whatever the plugin infers — check both
