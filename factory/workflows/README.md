# Repository workflow definitions

A repository can ship Factory workflow definitions as JSON files. Factory lists them next to the definitions of the
organization registry and can launch them, without any manual registration.

## Convention

```
<configDir>/factory/workflows/<workflowType>/<version>.json
```

`<configDir>` is the `configPath` of the AgentOS namespace of the destination: the directory that contains `agents/`,
`skills/`, ... (when `configPath` points to a file such as `coday.yaml`, its parent directory is used).

- Coday: `factory/workflows/<workflowType>/<version>.json` (the repository root is the config directory).
- Whoz / sprint: `coday/factory/workflows/<workflowType>/<version>.json`.

The file is the canonical definition, exactly the `definition` field returned by
`GET /api/factory/workflow-definitions/{workflowType}/{version}`. Its `workflowType` and `version` must equal the
directory and file names, otherwise the file is rejected (`WORKFLOW_FILE_PATH_MISMATCH`). Only these two levels are read.

## Immutability

A published version is never edited: a change is a new version, therefore a new file.

## How the catalog merges the two sources

- Same type, version and canonical hash in the registry and in the repository: one entry, provenance `Registry + Repo`.
- Same type and version with different hashes: a conflict. It is shown, never overwritten, and the identity cannot be
  launched until a new version is published.
- A file never reactivates an archived registry version.
- Archiving the registry copy of a conflicting version does not make the file launchable: the registry keeps one entry
  per version, archived forever. The file is then listed alone as not launchable
  (`WORKFLOW_DEFINITION_VERSION_ARCHIVED`); publish it under a new version.
- Factory only writes to the registry. Creating a flow in Factory never writes a repository file.

When a run is launched from a file-only definition, Factory copies that exact definition (version and hash) into the
registry. This copy is the durable pin of the run: later changes or deletion of the file do not affect existing runs, their
resumption or their relaunch.

The workstream `allowedWorkflowTypes` is enforced on every launch; a file is not an execution authorization.

## Refresh

Nothing is cached. After updating the checkout of the namespace `configPath` (for example `git pull`), the next request
sees the new files.

## Diagnostics

A file that cannot be used is never executed, not even partially, and is reported with its relative path:

| Code | Meaning |
| --- | --- |
| `WORKFLOW_FILE_INVALID_JSON` | The file is not valid JSON. |
| `WORKFLOW_FILE_INVALID_DEFINITION` | The definition is invalid (validator code and JSON path in the message). |
| `WORKFLOW_FILE_PATH_MISMATCH` | The location does not match the declared type/version. |
| `WORKFLOW_FILE_UNREADABLE` | The file could not be read. |
| `WORKFLOW_FILE_TOO_LARGE` | The file exceeds 512 KiB (or more than 500 files). |
| `WORKFLOW_FILE_OUTSIDE_ROOT` | The file resolves (symlink) outside `factory/workflows`. |
| `WORKFLOW_REPOSITORY_UNAVAILABLE` | AgentOS unreachable, namespace inaccessible, or config directory missing on the Factory host. |

An absent `factory/workflows` folder is normal and is not reported.

## Sharing a registry workflow in a repository

1. Read the registry copy with `FACTORY_AUTHORING__get_definition`.
2. Write its `definition` object, unchanged, to `<configDir>/factory/workflows/<workflowType>/<version>.json`.
3. Validate it with `FACTORY_AUTHORING__validate_definition`: the returned `definitionHash` must equal the registry one.
4. Open a pull request, merge it, then update the checkout of the namespace `configPath`.

## Shipped workflows

- `coday-ticket-delivery/1.0.0.json`: the default Coday delivery flow, adopted from the registry definition
  `ticket-delivery@2.3.0` (only `workflowType`, `version` and `title` differ). Its code step `github-pr-checks` needs
  the GitHub key assigned to the workstream of the run (Factory Admin page).
- `coday-ticket-delivery/1.1.0.json`: same flow as 1.0.0 (1.0.0 stays pinned by existing runs and is never edited), plus
  the merge-conflict replay: when `github-pr-checks` confirms a merge conflict of the pull request with its base branch,
  the failure is routed by `fail.return` to the architect, who merges the base branch into the work branch (the merge
  commit is the only commit allowed besides the plan). A missing required approval does not return: the step keeps
  polling (`waiting_external`).
