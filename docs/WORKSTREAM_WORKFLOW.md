# Workstream Branch Architecture

A **workstream** is a parallel delivery lane for a multi-issue initiative. It gives the
initiative its own branch family and its own artifact build, so that related issues
integrate and get reviewed together — without blocking or polluting `master`.

Coday's workstreams produce **artifacts, not deployments**. There is no environment to
deploy to; the workstream build publishes a coherent prerelease artifact set (npm packages
+ AgentOS JARs) that an external system downloads exactly as it downloads release artifacts
today.

---

## Branch taxonomy

| Branch type | Pattern | Example |
|---|---|---|
| Workstream | `workstream/<slug>/<base>` | `workstream/talent-portal/master` |
| Work | `work/<slug>/issue-XXXX-description` | `work/talent-portal/issue-0585-sync` |

The `<slug>` is the workstream identifier and is shared by both branch types.

> **The slug is semver-constrained.** It is embedded in a prerelease version identifier, so
> it MUST match `^[a-z0-9]+(-[a-z0-9]+)*$` — lowercase alphanumerics and single hyphens only.
> No underscores, no slashes, no dots. This is validated in CI; an invalid slug fails the
> workstream build ("Derive slug" step) with an explicit message rather than surfacing later as
> an obscure npm error.

### `workstream/<slug>/<base>`

The shared integration point and the **PR target** for all work branches in the initiative.

- Tracks its base branch (normally `master`) via the **Workstream Sync** workflow.
- Never receives direct commits — only base syncs and merged work PRs.
- **Every push to it triggers Workstream Build**, publishing a full prerelease artifact set
  (a merged work PR, or a base sync from `master`).

### `work/<slug>/issue-XXXX-description`

One developer's (or agent's) branch for one issue, within the initiative.

- Branched from `workstream/<slug>/<base>`, not from `master`.
- PR target is `workstream/<slug>/<base>`.
- Retains Coday's standard issue-number naming convention, prefixed with `work/<slug>/`.
  No base suffix — the workstream parent determines the base.
- On a passing PR validation, the PR is **automatically merged** into the workstream branch
  **only if it carries the `automerge` label** (opt-in). The label may be added before, during
  or after validation: `automerge-to-target` in `validate.yml` reads it live after `merge-gate`,
  and `automerge-on-label.yml` handles a label added after a green validation. The resulting
  push builds the artifacts. Without the label, the PR is validated but left for a manual merge.

> **Work branches are not auto-synced.** Unlike the upstream design this was adapted from,
> Coday does not push workstream updates into active work branches automatically. Coday's
> worktree workflow means agents are frequently mid-task in a worktree with a dirty tree;
> a bot push there is disruptive rather than helpful. Syncing is a manual
> `workflow_dispatch` instead.

---

## Workflows

| Workflow | Trigger | Responsibility |
|---|---|---|
| `workstream-sync.yml` | push to `master` | Merge `master` into every `workstream/*/master` |
| `validate.yml` *(extended)* | PR into `master`, `hotfix/*`, `workstream/**` | Existing validation + `automerge-to-target` (merges if labelled `automerge`) |
| `automerge-on-label.yml` | PR labelled `automerge` into `workstream/**` | Merge if `merge-gate` is already green on the head SHA |
| `workstream-build.yml` | push to `workstream/**` | Version, build, publish prerelease artifacts |

### Build trigger

The build triggers on every push to `workstream/**`: an automerged work PR, a base sync from
`master`, or any other push. Artifacts are therefore published **after** a work PR is merged,
not before: the merge is gated by PR validation (and branch protection), and the build
publishes the resulting stable state of the workstream.

### Flow

```mermaid
sequenceDiagram
    actor Dev
    participant master
    participant ws as workstream/slug/master
    participant work as work/slug/issue-XXXX
    participant art as Artifacts

    Note over master,ws: workstream-sync.yml
    master->>ws: merge master into workstream

    Dev->>work: push commits

    Note over work,ws: validate.yml (PR work -> workstream)
    work->>work: validate-ts / validate-jvm / merge-gate
    work->>ws: automerge-to-target (if labelled automerge, RELEASE_PAT)

    Note over work,ws: automerge-on-label.yml
    work->>ws: automerge-on-label (label added after green merge-gate, RELEASE_PAT)

    Note over ws,art: workstream-build.yml (push to workstream)
    ws->>art: JARs (GitHub prerelease), then npm (dist-tag) last
```

---

## Versioning

Every workstream build publishes the **complete** release set at one coherent prerelease
version:

Every build produces **three identifiers**, all carrying the literal keyword `workstream`
followed by the slug, so an artifact is self-identifying as a workstream build from any one
of them alone:

```
version:   0.0.0-workstream-talent-portal.4
           │     │                       └── n
           │     └── keyword + slug
           └── fixed null base (see below)

git tag:   workstream-talent-portal-4
npm tag:   workstream-talent-portal
```

`n` is a **per-workstream counter**: the build lists `refs/tags/workstream-<slug>-*`, takes the
highest numeric suffix, and increments. Each workstream therefore gets a clean `1, 2, 3, …`
independent of every other workstream.

Worked example: slug `forge`, with `workstream-forge-3` as the highest existing forge tag —
the version is **`0.0.0-workstream-forge.4`** and the git tag is **`workstream-forge-4`**.

### Why the base is a fixed `0.0.0`

Workstream artifacts are deliberately **decoupled from the repo's release line**. An earlier
scheme derived the base from the latest `release/*` tag (`3.28.1-forge.4`), which wrongly
implied *"the next patch release, slightly modified"* — when these are independent integration
builds that may never reach `master` at all.

`0.0.0` is a deliberate null: it claims no release lineage, and it sorts below every real
release, so a workstream prerelease can never be resolved ahead of a genuine version by any
semver range.

**Some numeric base is unavoidable.** npm requires a valid semver `X.Y.Z` triple, so the
version cannot be the bare `workstream-forge.1`. The git tag and npm dist-tag are not
semver-constrained and therefore carry the clean form. `0.0.0` is the minimal compliant choice
that asserts nothing.

Two consequences worth noting:

- **The `release/*` tag lookup is gone entirely.** This workflow no longer reads that namespace
  (it still never writes it — rule 1 holds). The deleted lookup was also the step that failed
  with exit 141; that failure mode is now structurally impossible here.
- **Verified against nx 23.1.1**: `deriveNewSemverVersion()` validates the specifier with
  `semver.valid()` only — there is **no monotonicity check** — so stamping `0.0.0-…` over a
  current version of `3.28.0` is accepted rather than rejected as a downgrade.

### Why the keyword is repeated in all three identifiers

The `workstream-` prefix inside the semver prerelease is **mandatory** and enforced by
`isValidWorkstreamVersion` in `scripts/utils/workstream-validators.ts`; the build fails fast
without it. It means a bare version string read out of a `package.json`, a lockfile, or a
running service's `/version` endpoint is immediately recognisable as a workstream build,
without the reader needing to know the set of valid slugs.

The validator checks **shape, not base policy** — it accepts any numeric `X.Y.Z`. Hardcoding
`0.0.0` there would make the base decision impossible to revisit without editing the validator.

### Why a per-slug counter, not `GITHUB_RUN_NUMBER`

`GITHUB_RUN_NUMBER` is scoped to the **workflow file**, not the workstream. With two live
workstreams the sequences interleave — `forge.1`, `talent.2`, `forge.3`, `talent.4` — so each
workstream's own numbering is gappy and conveys nothing. Reading the counter back from the
slug's own tags gives each workstream a contiguous sequence, and makes the tag namespace
self-describing: `git tag --list 'workstream-forge-*'` is the complete, ordered build history
for that workstream.

### npm is published last

The npm dist-tag `workstream-<slug>` is what consumers install, and `coday-web` downloads its
AgentOS/Factory JARs at startup from the GitHub prerelease of the **same version**. The
`publish-npm` job therefore runs at the very end of `workstream-build.yml`, `needs`-ing the
`prerelease` job (which itself waits for the two JVM build jobs; each builds its JARs, then publishes them to GitHub Packages from the same workspace, only once every JAR of that platform has built).
The dist-tag only moves once everything it depends on can be downloaded. Publishing npm first
opened a window where a freshly published tag pointed at a version with no JARs yet.

Inside `publish-npm`, `scripts/workstream-release.ts` stamps the version, then builds **all** the
npm packages in one `nx run-many` step, and only then publishes. A single build failure exits
non-zero with nothing published. Without this gate, `releasePublish` published each package as soon
as its own build was done, which produced the partial sets `0.0.0-workstream-forge.310` and `.311`
(`coday-web` on npm, `coday-client` missing).

If an earlier job fails, npm is never published and the reserved tag is left dangling. If only
`publish-npm` fails, re-running that job is safe: a build failure published nothing, and the nx
publish executor treats an already-published version as success.

### The tag is a reservation, pushed *before* publishing

The counter is read-modify-write over shared state, which makes ordering load-bearing:

1. **The tag is pushed immediately after the version is computed**, before any npm publish.
   If the tag were created at the end (as it was when the counter was `GITHUB_RUN_NUMBER`,
   which is collision-free by construction), a failure between the npm publish and the release
   creation would burn a version on npm while leaving no tag. The next run would recompute the
   *same* `n`, and npm would reject the publish — published versions are immutable. The
   pipeline would wedge until someone intervened manually.

   Pushing first makes the counter consumed at the moment it is computed. A failed build leaves
   a dangling tag with no release: cheap, self-evident, and strictly better than a poisoned
   counter.

2. **The `concurrency` group is now a correctness mechanism**, not merely a guard against
   partial artifact sets. Two concurrent builds on the same workstream branch would read the
   same `n` and the second tag push would be rejected. Same-slug serialisation is what makes
   the read-modify-write atomic in practice. Builds for *different* slugs may safely overlap —
   they touch disjoint tag namespaces, exactly the property a per-slug counter has and
   `GITHUB_RUN_NUMBER` did not.

3. **`fetch-depth: 0` protects the counter, not just the release lookup.** A shallow clone
   makes the release lookup fail loudly, but would make the counter lookup silently reset to
   `1` and collide with an already-published npm version.

### Consumption

Consumers install workstream artifacts by exact version or by the `workstream-<slug>` dist-tag,
never by semver range:

```bash
npm i @whoz-oss/coday-web@workstream-forge          # latest forge build
npm i @whoz-oss/coday-web@0.0.0-workstream-forge.4  # a specific one
```

### Why the full set, never `nx affected`

`nx.json` defines a **single fixed release group** over `tag:platform:npm` and
`tag:platform:jvm`; `scripts/release.ts` releases everything under one `workspaceVersion`.
Consumers rely on that lockstep invariant — most visibly in
`libs/desktop-core/src/lib/coday-web-spec.ts`, where a packaged desktop app resolves its
server as `@whoz-oss/coday-web@<app.getVersion()>`, valid only because every artifact
shares a version.

Publishing a partial set would break that coherence. Workstream builds therefore run
`nx run-many` across the whole set, including projects with no changes.

### Three inviolable rules

These are not stylistic preferences. Each one, if violated, causes damage that is silent at
the time and surfaces later somewhere unrelated.

**1. Never create a `release/*` tag.**
`nx.json` sets `releaseTag.pattern: release/{version}`, and version derivation finds the most
recent matching tag and walks conventional commits forward from it. A `release/*` tag created
by a workstream build silently corrupts the *next real release on `master`*, which computes
its bump from the wrong baseline. Workstream tags live in a disjoint, **flat, dash-only**
namespace: `workstream-<slug>-<n>` — for example `workstream-forge-4`. The workstream build
now neither writes **nor reads** the `release/*` namespace: its version base is a fixed
`0.0.0`.

The flat form is deliberate. A hierarchical tag (`refs/tags/workstream/<slug>/<n>`) mirrors the
branch taxonomy in `refs/heads/workstream/<slug>/<base>`, which invites refname ambiguity and is
awkward to glob or pass to `gh release download`. The flat form supports
`git tag --list 'workstream-<slug>-*'` directly — which is also precisely how the build reads
its own counter back.

**2. Never run `releaseChangelog`.**
It commits version bumps and `CHANGELOG.md`, tags, and pushes. On a workstream branch all
three are wrong, and the committed version bumps would then conflict on every subsequent base
sync from `master`. Workstream builds stamp versions in the working tree and never commit them.

**3. Never publish to the `latest` dist-tag.**
npm publishes use `--tag workstream-<slug>`. A prerelease moving `latest` is the single most
damaging failure mode available here — it would reach every consumer of the package.

### Artifact destinations

npm authentication uses **OIDC trusted publishing** (`id-token: write` + `registry-url` on
`setup-node` + `NPM_CONFIG_PROVENANCE`), exactly as `release.yml` does. There is no static npm
token in this repository — do not introduce a `NODE_AUTH_TOKEN` / `NPM_TOKEN` reference.

| Artifact | Destination |
|---|---|
| npm packages (`client`, `factory-cockpit`, `server`, `web`) | public npm, dist-tag `workstream-<slug>` |
| AgentOS JARs + `checksums.sha256` | GitHub **prerelease**, tag `workstream-<slug>-<n>` |
| JVM artifacts | GitHub Packages |
| Desktop installers | macOS `.pkg` of Coday Desktop (`Coday-<version>.pkg`), attached to the GitHub prerelease `workstream-<slug>-<n>` by the `attach-desktop` job, after `publish-npm` (built by `build-desktop`, in parallel with the JAR builds); Windows NSIS installer (`Coday-Setup-<version>.exe`, x64, unsigned), attached the same way by `attach-desktop-windows` (built by `build-desktop-windows`) |

The GitHub prerelease mirrors the asset layout of a normal release, so an external consumer
downloads workstream artifacts exactly as it downloads release artifacts. Prereleases are
marked `prerelease: true` so they never appear as "latest release".

The macOS installer follows the same rules as the rest of the set: `build-desktop` stamps
`apps/desktop/package.json` with the workstream version **in the working tree only** (never
committed), which is what `app.getVersion()` returns in the packaged app, so the installed app runs
`pnpm dlx @whoz-oss/coday-web@<that exact version>`. `attach-desktop` waits for `publish-npm` so the
pinned npm version exists when the installer appears, and a desktop failure (signing, notarization,
runner) never blocks or delays the npm packages and the JARs.

The Windows installer follows the same rules through its own pair of jobs, `build-desktop-windows` and
`attach-desktop-windows`, kept separate from the macOS pair so that a failure of one platform never
prevents the other installer from being attached. It is not code-signed (no Windows certificate in the
repository secrets).

---

## Merge policy

| PR | Merge strategy |
|---|---|
| `work/*` → `workstream/*` | **Squash** (standard Coday rule) |
| `workstream/*` → `master` | **Merge commit** — explicit exception |

### Why the exception exists

`nx release` derives both the version bump and the changelog from conventional commits on
`master`. Squashing a workstream into `master` would collapse a multi-issue initiative into a
*single* commit — one changelog entry, and one version bump derived from whichever type
happened to be in the PR title. A twelve-issue initiative would lose eleven issues' worth of
release history.

A merge commit preserves the individually-squashed per-issue commits, so `nx release` sees and
reports each one. This is the only sanctioned exception to Coday's mandatory-squash rule.

---

## Operational notes

### Cross-workflow pushes require `RELEASE_PAT`

Pushes and merges made with the default `GITHUB_TOKEN` **do not trigger downstream workflows**.
The automerge (`validate.yml`) and the base sync both write to the workstream branch and feed
`workstream-build.yml`. Using `GITHUB_TOKEN` anywhere in the chain makes it silently
half-work: the merge succeeds, the build never runs.

### Concurrency

**There is no `split()` function in GitHub Actions expressions.** The complete set is `contains`,
`startsWith`, `endsWith`, `format`, `join`, `toJSON`, `fromJSON`, `hashFiles`, plus the status
checks. An earlier version of this document prescribed `split(github.base_ref, '/')[1]`; that
was wrong and must not be reintroduced.

Because `concurrency` is evaluated *before any step runs*, a slug derived in a shell step is also
unavailable to it. The actual groups are:

| Workflow | Expression | Resolves to (slug `forge`) |
|---|---|---|
| `validate.yml` (automerge) | `workstream-${{ github.base_ref }}` | `workstream-workstream/forge/master` |
| `automerge-on-label.yml` | `workstream-${{ github.base_ref }}` | `workstream-workstream/forge/master` |
| `workstream-build.yml` | `workstream-build-${{ github.ref_name }}` | `workstream-build-workstream/forge/master` |

The build group is **deliberately different** from the automerge group: with the same string,
a long-running build and a quick automerge would share one group (one running, one pending run)
and could replace each other's pending run, silently dropping one. Automerges serialise among
themselves; builds serialise among themselves, which is what protects the tag counter.

If true cross-workflow serialisation ever becomes necessary, the options are to flatten the
branch taxonomy so the slug is a whole leading ref segment, or to route through `workflow_call`
passing the slug as an input so `inputs.slug` is directly usable in `concurrency.group`.

When reviewing any change here, write out the literal group string each workflow produces for
one concrete slug and confirm byte-equality. Do not trust an inline comment claiming they match.

`cancel-in-progress: false` everywhere. Cancelling a build can leave a partial artifact set;
cancelling an in-flight merge is never useful.

`workstream-sync.yml` uses a fixed `workstream-sync` group, since it serialises only against
itself. Each branch it syncs triggers its own build.

### The fork guard must be job-level, not step-level

A step-level `if` with `exit 0` only ends *that step* — every later step still runs, so the
checkout and push would proceed and fail with an opaque 403. The fork condition therefore belongs
in the **job-level `if`**:

```yaml
github.event.pull_request.head.repo.full_name == github.repository
```

A fork PR then shows as a cleanly *skipped* job rather than a failed one.

### Merge conflicts are signal, not noise

An automerge that fails (conflict with the workstream branch, unmet branch protection, or a
head that moved since validation) means the PR is **not** in the workstream. The job must fail
loudly and comment on the PR. `--match-head-commit` pins the merge to the validated SHA, so a
push made after validation can never be merged unvalidated.

### Base-sync conflicts on version files are rarer than they look — and MUST NOT be auto-resolved

`release.yml` rewrites `CHANGELOG.md`, every `apps/*/package.json` version field, and
`agentos/gradle/libs.versions.toml` on each release, so it is tempting to assume every sync from
`master` will conflict on those files and to add a blanket `.gitattributes` merge strategy.

**That assumption is wrong, and the mitigation is dangerous.**

Because of rule 2, the workstream branch **never commits version stamps** — workstream builds
stamp versions in the working tree only. The version line in `apps/*/package.json` and the
`agentosSdk` / `agentosService` keys in `libs.versions.toml` are therefore *unmodified* on the
workstream side. Git merges line-by-line, not file-by-file, so a work branch that adds a
dependency to `package.json` merges cleanly with a master release that changed only the version
line.

**This only holds if a release rewrites nothing but the `version` field.** Git treats adjacent
modified lines as a single hunk: if a release rewrites a line next to one the workstream added,
the sync conflicts. That is exactly what happened with `apps/web/package.json` while its internal
dependencies were pinned to literal versions (see *Internal dependencies MUST use `workspace:*`*,
below).

A real conflict in these files means two sides genuinely changed overlapping lines — which is
information, not noise.

**Never auto-resolve these files at file level, in either direction:**

- `--ours` would freeze the workstream's version files at a stale release version, making the
  conflict recur and worsen on every subsequent sync.
- `--theirs` would discard legitimate work-branch edits elsewhere in the same file — a new
  dependency in `package.json`, a new library version in `libs.versions.toml`. Silent data loss.

`CHANGELOG.md` is the single exception: it is append-only and exclusively master-authored, so
`git checkout --theirs -- CHANGELOG.md` is safe there and nowhere else.

For everything else the sync must **fail loudly** and open an issue or notify, requiring manual
resolution.

### Internal dependencies MUST use `workspace:*`

A dependency between two packages of the release group (e.g. `@whoz-oss/coday-web` →
`@whoz-oss/coday-client` / `-server` / `-factory-cockpit`) must be declared as `workspace:*`,
never as a literal version.

**Why — the failure it prevents.** Nx only links a `package.json` dependency to a local project
when the declared specifier is `workspace:*` / `*`, or when the local version *satisfies* the
declared one (`findDependencyInWorkspaceProjects` in nx 23.1.1). The release stamp then rewrites
only the dependency lines that have such an edge. With literal pins, a single drifted copy
silently breaks the chain:

1. A package that exists only on the workstream (here `factory-cockpit`) is never bumped by master
   releases, so its own `version` field lags behind (`3.40.0`).
2. Its line in `apps/web/package.json` sits between lines that master releases *do* rewrite, so it
   gets aligned with them (`3.40.1`) — by a conflict resolution or a release.
3. `satisfies('3.40.0', '3.40.1')` is false → no graph edge → the workstream stamp skips that line.
4. `coday-web@0.0.0-workstream-<slug>.<n>` is published depending on
   `coday-factory-cockpit@3.40.1`, which does not exist. Nothing fails until deployment.

**How `workspace:*` removes the problem rather than guarding it.**

- The version is written in exactly one place: each package's own `version` field. There is no
  copy left to drift.
- A `workspace:` specifier always creates the graph edge, whatever the versions.
- `preserveLocalDependencyProtocols` (default `true`) makes `nx release` leave these lines
  untouched, so releases no longer rewrite them and syncs no longer conflict on them.
- `releasePublish` runs `pnpm publish`, which substitutes `workspace:*` with the exact stamped
  version **in the published tarball only** (`3.40.2` on master, `0.0.0-workstream-<slug>.<n>` on
  a workstream). The repository always keeps `workspace:*`.

**Requirements.**

- The depending package must be a **pnpm workspace member** (it must not be excluded in
  `pnpm-workspace.yaml`), and `pnpm install` must have run in the publishing job — pnpm resolves
  the substitution from the linked local packages.
- Use `workspace:*`, not `workspace:^`: the latter publishes a range (`^0.0.0-workstream-…`),
  which breaks the exact-version lockstep consumers rely on.
- `npm pack` / `npm publish` do **not** substitute the protocol. To check a tarball locally, use
  `pnpm pack` and inspect `package/package.json` inside it. A `--dry-run` of the release scripts
  does not show the substituted versions either, since nothing is written to disk.

---

## Implementation reference

Verified against nx `23.1.1` (`node_modules/nx/dist/src/command-line/release/`). These are the
non-obvious mechanics; see the inline rationale in each workflow for the rest.

### Version computation

```bash
# Per-slug counter. The sed pattern anchors on a PURE-NUMERIC suffix, so legacy tags
# carrying a full version (workstream-forge-3.28.1-forge.3) contain dots, do not match,
# and are ignored — migrating to this scheme requires no tag cleanup.
#
# PIPE SAFETY: sed, sort and tail each consume their entire input before emitting, so
# none closes the pipe early. This is NOT the `| head -1` hazard described below.
LAST_N=$(git for-each-ref --format='%(refname:strip=2)' "refs/tags/workstream-${SLUG}-*" \
           | sed -n "s/^workstream-${SLUG}-\([0-9][0-9]*\)$/\1/p" \
           | sort -n | tail -1)
N=$(( ${LAST_N:-0} + 1 ))

VERSION="0.0.0-workstream-${SLUG}.${N}"
TAG="workstream-${SLUG}-${N}"
```

`fetch-depth: 0` is mandatory — and here it guards against a **silent** failure, not a loud
one. A shallow clone yields an empty tag list, so the counter resets to `1` and collides with
an already-published npm version. There is no guard for this, because an empty tag list is
indistinguishable from a genuinely new workstream. `filter: tree:0` is fine — partial clone
affects blob/tree fetching, not tags.

> **Historical note — the `release/*` lookup this step used to contain.** The base was once
> derived from `git tag --list 'release/*' --sort=-v:refname | head -1`, which killed the first
> real workstream build with exit 141. `head -1` closes the pipe after one line, but
> `git tag --sort` must buffer and emit *all* matches; with 240+ `release/*` tags git writes
> into a closed pipe, takes SIGPIPE and exits 141. These workflows set
> `defaults.run.shell: bash`, which GitHub expands to `bash --noprofile --norc -eo pipefail {0}`
> — note `pipefail`, which the implicit Linux default (`bash -e {0}`) does **not** set. Under
> `pipefail` the SIGPIPE becomes the pipeline's exit status and `-e` kills the step.
>
> A secondary lesson: the `[ -z "$LAST_TAG" ]` guard that followed never ran — `set -e` killed
> the script one line earlier. Under `-e`, validate the *exit status* of the producing command,
> not only the emptiness of its result.
>
> The lookup no longer exists (the base is a fixed `0.0.0`), but the `| head` hazard applies to
> every pipeline in this repo running under an explicit `shell: bash`. Prefer
> `git for-each-ref --count=1` over `git tag --list | head -1` wherever a single tag is needed.

### nx programmatic API

The no-commit / no-tag prerelease flow is a supported path, not a workaround:

- `releaseVersion({ specifier: '0.241.0-talent-portal.47' })` stamps every `package.json` with
  that exact string. All git operations are guarded by `args.gitCommit ?? config.version.git.commit`,
  and `nx.json` already sets `commit: false` / `tag: false`. Nothing is committed, tagged, staged,
  or pushed.
- Passing a `specifier` **skips conventional-commit resolution entirely**, so
  `conventionalCommits: true` in `nx.json` does not interfere.
- `releasePublish({ tag })` forwards to `npm publish --tag`. This is the supported mechanism for
  the `workstream-<slug>` dist-tag.
- JVM projects have a no-op `nx-release-publish` target, so `releasePublish` exits 0 for them
  without publishing. JVM artifacts go through the Gradle `publish` target, exactly as on master.

### Script structure

Extract a shared `scripts/utils/release-steps.ts` exposing `stampVersion(exactVersion, dryRun)`
and `publishPackages(releaseGraph, versionData, distTag, dryRun, options?)`. `stampVersion` owns the
`updateTomlVersions` call, which must run after version computation and before any publish.

- `scripts/release.ts` (master) — keeps `releaseChangelog()`, which is **never shared**.
- `scripts/workstream-release.ts` — takes `--version` and `--slug`, calls the two shared
  functions, and never imports `releaseChangelog`. That omission is the entire safety guarantee.

### Automerge job specifics

- **Opt-in by label**: a PR is merged only if it carries the `automerge` label. There is no
  opt-out label. Two entry points converge on the shared script
  `.github/scripts/automerge-to-workstream.sh`, which reads the **live** labels, state and head
  SHA (the event payload is a snapshot taken when the run started) and does nothing, successfully,
  when the label is missing, the PR is merged, closed or draft, or the head moved since
  validation.
  - `automerge-to-target` (`validate.yml`) runs after `merge-gate` and covers a label added
    before or during validation. Its job-level `if` must **not** filter on the label: the payload
    snapshot would miss a label added during validation. The script decides.
  - `automerge-on-label.yml` (`labeled` on `workstream/**`, only for the `automerge` label) covers a
    label added after a green validation. It looks up the latest `merge-gate` check run on the
    head SHA and runs the script only if it is `completed/success`; otherwise it exits green
    without merging (a running validation merges by itself, a red or skipped one is rerun by the
    next push or by `ready_for_review`).
  - `labeled` is deliberately **not** a trigger of `validate.yml`: it would rerun validation and
    create `skipped` check runs on the same SHA, which Factory counts as green and which could
    mask a red check. `automerge-on-label.yml` defines no job named like a validation job.
  - Removing the label after the merge was requested cancels nothing.
- Slug comes from `github.base_ref`; cross-check it against the slug in `github.head_ref` and fail
  with a PR comment on mismatch (a `work/foo/*` PR targeting `workstream/bar/master` is a user
  error).
- Merges with `gh pr merge --auto --match-head-commit <validated sha>` using `RELEASE_PAT`;
  falls back to an immediate merge if auto-merge cannot be enabled. Requires
  "Allow auto-merge" on the repository for the `--auto` path.
- Requires `permissions: contents: write` and `pull-requests: write`.
- **Fork guard**: `pull_request` events from forks have no secrets and no write permission, so the
  automerge would fail obscurely. The job-level `if` skips it when
  `github.event.pull_request.head.repo.full_name != github.repository`. We deliberately do *not* use `pull_request_target`, which would run fork-authored code
  with full secret access.

### `agentos-service` JAR naming

`bootJar` forces `archiveFileName = agentos-service.jar` with no version. The workstream upload
must replicate the rename to `agentos-service-<version>.jar` that `release.yml` performs, to
preserve the `<artifactId>-<version>.jar` contract consumers rely on.

---

## Lifecycle

**Starting an initiative**
1. Choose a slug matching `^[a-z0-9]+(-[a-z0-9]+)*$`.
2. Create `workstream/<slug>/master` from `master`.

**Working an issue**
1. Branch `work/<slug>/issue-XXXX-description` from the workstream branch.
2. Open a PR targeting `workstream/<slug>/master`. Add the `automerge` label to have it merged
   when validation is green (before, during or after validation).
3. On green CI, a PR labelled `automerge` is merged into the workstream, which triggers a build
   of the new workstream state. A PR without the label is validated but left for a manual merge.

**Closing an initiative**
1. Open a PR from `workstream/<slug>/master` to `master`.
2. **Merge commit** — not squash.
3. Delete both branches. Optionally deprecate the npm dist-tag.
