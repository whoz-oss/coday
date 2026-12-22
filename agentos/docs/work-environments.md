# Work environments and runners

Status: **concepts**, nothing implemented yet. This page settles the vocabulary and the boundaries that #2242 (work
environment) and #2254 (remote runners) build on. Implementation comes in small steps, each one with its own PR.

## Concepts

- **Work environment.** A working directory where the tools of a case run: files, shell, tmux, Git, build. A case
  works in one environment at a time, its *current* environment, and can change it; each change is a case event.
  Several cases can use the same environment at once. An environment has no members, memory or configuration of its
  own.
- **Runner.** What hosts the work environments of one namespace: it builds them, runs their tools and removes them. It
  is the only one that knows their real paths. The central instance is the **default runner**, which runs in the
  AgentOS process; other runners connect to it from a developer's machine or from the cloud.
- **Recipe.** How a runner gets its environments. Every runner has exactly one, with a **capacity**, the maximum number
  of environments it hosts:
  - **fixed**: one existing directory (a clone), declared by the runner. Never created or deleted from Coday.
  - **built**: environments created on demand, for example Git worktrees or clones of a repository, with a setup
    command.

## Rules

1. **A runner belongs to one namespace**, and optionally to **one user**.
   - Without a user it is a namespace runner: any member who can write a case may use its environments.
   - With a user it is a personal runner: only that user manages it and its environments, and only that user chooses
     it for a new environment. Adding other users to a case that uses one of its environments lets them act there,
     on purpose. The case shows on which runner it acts.
2. **The recipe belongs to the runner.** The namespace does not describe how to build environments. The namespace Git
   settings used for worktrees today are the recipe of the default runner.
3. **The namespace root is the fixed environment of the default runner**, and the default environment of new cases.
   It is optional: a namespace whose configuration lives only in the database has no root. Its recipe for other
   environments (for example worktrees of the namespace repository) is separate from `configPath`.
4. **Environments of one namespace need not hold the same code.** An agent working on several projects may use
   environment A, then environment B, one at a time. Nothing enforces a shared repository.
5. **Paths are resolved as late as possible, through tokens.** Configuration is always read from the namespace
   (`configPath` or the database), never from an environment. Integrations name paths with tokens such as
   `{{NAMESPACE_CONFIG_PATH}}` and `{{WORK_ENVIRONMENT}}`, replaced for each run with the paths of the current
   environment. An integration whose token the current environment cannot serve is left out of the run with a
   warning, never pointed at another directory.
6. **Availability belongs to the runner.** When a runner is offline, its environments still exist but cannot be
   reached: their tools are left out of the runs with a warning, central tools keep working, and nothing is replayed
   blindly. A removed environment is a different state: its cases go back to the namespace root, with an event.
7. **Placement is automatic for namespace runners.** A new environment goes to a namespace runner that is online,
   has a built recipe and is below capacity, choosing the one with the fewest active environments. A personal runner
   is used only when its owner chooses it.
8. **Removal is explicit.** Deleting a case removes nothing on disk. An environment is deleted by its creator or a
   namespace admin, never by a tool.

## The cases this covers

| Situation | Runner | Recipe |
| --- | --- | --- |
| The central instance today | default, namespace | fixed (the root) and worktrees of the namespace repository |
| My machine, one clone | personal | fixed, capacity 1 |
| My machine, worktrees on demand | personal | built (worktree), capacity N |
| N cloud machines creating environments | N namespace runners | built, each with its capacity |
| N machines, one clone each | N namespace runners | fixed, each capacity 1 |

All of them can be combined in one namespace.

## Not ours to build

We build what is specific to Coday: the link between a case and its environment, routing tools between AgentOS and a
runner within an agent run, a local policy that can only narrow what AgentOS sends, and a thin runner with the
built-in recipes. We do not build machine provisioning or a scheduler: cloud machines and sandboxes come from existing
products, through a runner or a recipe adapter. A review of prior art (OpenHands runtimes, agent sandboxes,
self-hosted CI runners, devcontainers, MCP) is due before the protocol is designed.

## Open questions

- The default runner's recipe: one per namespace, or several (several repositories)?
- Lifetime of an environment on a cloud runner that disappears: lost visibly, or movable to another runner?
- How a personal runner proves which namespaces it may serve (#2254: device grant, registration token).
- Whether the root, as an environment, gets an id of its own or stays implicit.

## Related

- [git-workspaces.md](git-workspaces.md): the worktrees of the default runner, as they work today.
- #2242 (work environment), #2254 (remote runners).
