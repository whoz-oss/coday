# Data retention

AgentOS can delete, for good, the cases nobody touched for a while, and any single message on request. Everything here is
off unless an operator turns it on.

## Settings

Read at startup. Each has an environment variable.

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `agentos.retention.enabled` | `AGENTOS_RETENTION_ENABLED` | `false` | Turns the daily purge on. Off: the purge does not exist in the application. |
| `agentos.retention.case-max-age-days` | `AGENTOS_RETENTION_CASE_MAX_AGE_DAYS` | none | Age, in days, after which a case is purged. Required, and positive, when the purge is enabled: the service refuses to start otherwise. |
| `agentos.retention.only-personal-integrations` | `AGENTOS_RETENTION_ONLY_PERSONAL_INTEGRATIONS` | `false` | Purge only the cases that used a personal integration (see below). Other cases are kept whatever their age. |
| `agentos.retention.dry-run` | `AGENTOS_RETENTION_DRY_RUN` | `false` | Count what would be purged and log the counts; delete nothing. Use it to check a setting before enabling it for real. |
| `agentos.retention.cron` | `AGENTOS_RETENTION_CRON` | `0 30 3 * * *` | When the purge runs: a Spring cron expression, in UTC. |

A first run is best made with `dry-run` on: the log line `[Retention] dry run done: ... eligible=N` says how many cases would
go.

## What the purge selects

The purge looks at top-level cases. A case is purged with all its sub-cases, when the **last activity of the family** is
older than `case-max-age-days`. The last activity is the most recent event of the family (a message, a tool call, a status
change: any event), or the creation of its most recent case when it has no event. A new message in a sub-case therefore
keeps the whole family. Renaming a case, a generated summary or a Git observation do not count as activity.

A case that is already soft-deleted (deleted from the list) is purged too: the ordinary deletion only hides a case, its
data is still stored. A case with a run in progress on this instance is never purged.

With `only-personal-integrations`, a family is purged only if one of its cases used a **personal integration**: a
credential of an Auth Setting of the user (user-global, or user x namespace) was handed to an integration while the case ran.
The case records it the first time this happens (`Case.usedPersonalIntegration`, not shown in the API); a case created
before this setting existed counts as not having used one. An integration that only uses a shared (platform or namespace)
setting does not mark the case.

## What is removed

For each purged family, in this order, so that an interrupted run is finished by the next one:

- the files of its cases (their exchange directories, whatever they hold);
- its Git worktree, through the same cleanup as a deleted case. A worktree that holds uncommitted work, is locked or is still
  used by a process is **kept**, and the family with it, until a later run can release it. Nothing is forced;
- its events, with the nodes and relationships they hold;
- the feedback given in it, comments included, and the notifications about it, deliveries included;
- its workspace binding;
- the case nodes, with their relationships: the roles of users on them, favourites, read marks.

Users, namespaces and agents stay. **Usage records stay** too: they hold tokens and costs, never any content, and the cost
reports rely on them.

Only one instance runs the purge of a given day when several share a database: the first to start it creates a marker
(`RetentionRun`, one per UTC day) that the others find. A day missed because the service was down is not caught up; the
next run covers everything that is then old enough.

The logs of the purge carry ids and counts only, never content.

## Deleting one message

Deleting a message of an idle case (`DELETE /api/cases/{caseId}/messages/{eventId}`) is a hard delete, and removes with it:

- the event node and its relationships;
- the feedback given on it;
- the voice recording it referenced, if any (the other files of the case stay: they belong to the case);
- the mention notifications that quote it;
- the summary of the case, which was generated from the messages and may quote it. It is cleared, and the next turn that
  settles writes a new one from what is left.

The summary and the notifications are copies of the message: they are the reason this is more than removing one node.

## What retention does not cover

- **Backups.** The data stays in the backups of the database and of the files until they rotate. Retention shortens what
  the running system holds, not what a snapshot taken earlier holds.
- **Logs.** AgentOS logs ids and counts, not content, but what is already in a log (application logs, a log aggregator) is
  outside it.
- **External systems.** What an agent wrote to another system (a ticket, a repository, a chat, a mail) is not removed.
- **Other copies made by people**, such as a debug export someone downloaded: it is generated on demand and stored nowhere by
  AgentOS.
- **Data of a model provider.** What a provider keeps of the requests it received follows its own terms.

The export, search and deletion of the data of one user are not part of this feature.
