# Builder Development Workflow

This document outlines the branch, commit, and pull request rules for contributing to the Coday repository as `Builder`
(without running any local build, lint, or test commands — CI executes all builds, lints, and tests).

## Choosing the Base Branch (do this first)

Before creating any branch (when the brief does not already give you an existing branch), determine whether the work
belongs to a **workstream**. Getting this wrong is costly: a branch cut from `master` instead of the workstream misses
the workstream's code, targets the wrong PR base, and skips the integration build reviewers rely on.

1. Look at the current branch (`git_status`).
2. If it is `work/<slug>/...` or `workstream/<slug>/...`, the work belongs to the `<slug>` workstream,
   unless explicitly instructed otherwise.
3. Otherwise, check whether the brief or the issue names a workstream.
4. If there is any doubt, ask before creating the branch.

| Situation | Branch from | Branch name | PR target |
|---|---|---|---|
| Work inside workstream `<slug>` | `origin/workstream/<slug>/<base>` | `work/<slug>/issue-XXXX-description` | `workstream/<slug>/<base>` |
| Standalone work | `origin/master` | `<type>/username/issue-XXXX-description` | `master` |

In a workstream, always use the `work/` prefix, never `feature/`, `fix/`, etc. Only `work/<slug>/*` PRs
are promoted to `integration/<slug>` and get prerelease artifacts. The conventional type (`feat`, `fix`,
...) goes in the commit message and the PR title, not in the branch name.

Always branch from the **remote** workstream or `master` (`git_fetch` first), never from an unrelated local branch.

## Branch Naming

Always follow these branch naming conventions:

```
# Standalone work (base and PR target: master)
fix/username/issue-XXXX-short-description    # For bug fixes
feature/username/issue-XXXX-feature-name     # For new features
refactor/username/issue-XXXX-description     # For code refactoring
docs/username/issue-XXXX-description         # For documentation updates
chore/username/issue-XXXX-description        # For maintenance tasks
build/username/issue-XXXX-description        # For build system changes

# Workstream work (base and PR target: workstream/<slug>/<base>)
work/<slug>/issue-XXXX-description           # Any change type inside the <slug> workstream
```

To find the workstream branch of a `work/<slug>/...` branch, keep the slug and look for
`workstream/<slug>/*` (usually `workstream/<slug>/master`). The workstream branch has a `<base>` suffix,
the work branch does not. See [WORKSTREAM_WORKFLOW.md](../WORKSTREAM_WORKFLOW.md).

## Commit Messages

Use conventional commit format:

```
fix: #XXXX short description       # For bug fixes
feat: #XXXX short description      # For features
refactor: #XXXX short description  # For refactoring
docs: #XXXX short description      # For documentation
test: #XXXX short description      # For test additions/changes
chore: #XXXX short description     # For maintenance tasks
build: #XXXX short description     # For build system changes
```

## Implementation Workflow

1. Enter the branch named in the brief (or choose the base branch and create the branch following the convention above).
2. Consider architectural impact before implementation. Follow SOLID principles and existing patterns. KISS: Keep It Stupid Simple.
3. Implement the minimal change and write the automated unit/integration tests matching the surrounding test patterns.
4. Do not run any local build, lint, or test command: CI is responsible for compiling, linting, and running the test suite.
5. Commit your changes using the conventional commit format and push the branch.
6. When asked to open a pull request, use the conventional commit format as the title (e.g., `feat: #XXXX short description`), targeting the workstream branch for `work/<slug>/*` branches, or `master` otherwise.

## Workstream Workflow

For multi-issue initiatives that need to integrate and be reviewed together before reaching
`master`, Coday provides a parallel delivery lane based on three branch types:
`workstream/<slug>/<base>`, `work/<slug>/issue-XXXX-desc`, and `integration/<slug>`.

Each work branch PR that passes CI is automatically promoted to the integration branch, which
publishes a coherent prerelease artifact set (npm packages + AgentOS JARs) that reviewers and
external systems can consume before the merge happens.

See [WORKSTREAM_WORKFLOW.md](../WORKSTREAM_WORKFLOW.md) for the full architecture.

## Pull Request Requirements

1. PR title must follow conventional commit format.
2. PR base must match the branch: `work/<slug>/*` → `workstream/<slug>/<base>`, everything else → `master`.
3. All commits in a PR must be squashed when merging (squash and merge is mandatory)
   - **Exception**: `workstream/* → master` PRs MUST use a merge commit, not a squash.
     Squashing would collapse a multi-issue initiative into a single changelog entry and a
     single version bump. See [WORKSTREAM_WORKFLOW.md](../WORKSTREAM_WORKFLOW.md#merge-policy).
4. Address all review comments before merging.
5. Wait for CI checks to pass before merging.
