# Scheduled Prompt

## Overview

A `ScheduledPrompt` fires a prompt against an agent on a recurring schedule, creating one
`ScheduledPromptRun` per slot and one `ScheduledPromptUserRun` per target user.

Execution is split into two phases handled by `SchedulerScanner` and `ScheduledPromptExecutor`:

- **Phase A — Claim** (`tickClaim`): discovers due prompts, inserts a Run, and materialises
  UserRuns via a single Cypher INSERT-SELECT.
- **Phase B — Consume** (continuous loop in `ScheduledPromptExecutor`): a producer +
  channel + worker-pool loop started by `@PostConstruct` claims PENDING UserRuns, creates
  a Case per user, injects the prompt, and monitors the launch. This loop runs
  independently of the claim tick and is kept alive by a watchdog (see below).

## Target members

By default a namespace scheduled prompt runs for every user the agent is deployed to in the namespace (through a
user group of the namespace or the namespace itself). `targetUserIds` narrows that set: when it is not empty, only
the listed users who are also deployment targets get a UserRun. A listed user who lost access, or was removed, is
skipped silently. The filter is applied in the materialisation query, so "run now" honours it too. A LOOP agent must
still reach a single user: selecting one member satisfies it. Platform prompts refuse a selection (422).

## Recurrence units

| Unit | Slots | `interval` |
|---|---|---|
| `WEEK` | every week, on the weekdays of `days` (or the weekday of `startDate`) | always 1 |
| `MONTH` | every month, on the day of the month of `startDate` (clamped to the last day of short months) | always 1 |
| `MINUTE` | `startDate@timeUtc + k * interval` minutes, `k >= 0` | 1–59 |
| `HOUR` | `startDate@timeUtc + k * interval` hours | 1–23 |
| `DAY` | `startDate@timeUtc + k * interval` days (86 400 s, in UTC: no daylight saving time) | 1–31 |

For MINUTE, HOUR and DAY, `timeUtc` is the time of the first run on `startDate`: the anchor of the series.
The bounds are validated on `RecurrenceDto` (400 otherwise). `interval` defaults to 1, and prompts stored
before it existed read as 1.

The next slot is always computed from the later of the claimed slot and now. After a downtime, the slots
that were missed are **skipped, not replayed**: the claimed slot runs once, and `nextRunAt` jumps to the
first slot after now. Without this, an every-minute prompt that was down for a day would replay 1 440
slots, one per tick.

The times are UTC. A schedule that seems to start later than expected is usually a time zone mix-up: the
form shows the local equivalent of the UTC time, and the lists show the next run in local time.

## Run now

`POST /api/scheduled-prompts/{id}/run` (WRITE permission on the prompt) starts one run immediately, to test
a prompt. It answers `202` with the `ScheduledPromptRun` (status RUNNING, or DONE when there is no target
user). The endpoint is not part of `ScheduledPromptApi`: it is additive, like the exchange endpoints.

A manual run goes through the same path as a scheduled slot (`ScheduledPromptManualTrigger`): a Run is
inserted CLAIMED with `trigger = MANUAL` and `scheduledFor = now`, then `materialize` creates one UserRun per
target user.

- It does **not** change `nextRunAt` or `enabled`, and it works on a disabled prompt.
- It never consumes the occurrence quota: `countCompletedRuns` ignores `MANUAL` runs.
- It still honours the overlap guard (409 while a run is CLAIMED or RUNNING; a manual run in progress makes the
  next scheduled slot SKIPPED) and, in Phase B, the execution window and the consume pause.

| Status | Cause |
|---|---|
| 404 | unknown prompt, or not visible to the caller |
| 403 | no WRITE permission |
| 409 | a run is already in progress, or the scheduler is disabled on the instance |
| 422 | platform prompt (no target user), or the agent is deleted or disabled |

## UserRun lifecycle

```
PENDING → RUNNING → DONE
                  → TIMEOUT   (Case still running after launchTimeoutSeconds — monitoring released)
                  → FAILED    (Case ERROR/KILLED, or exception during Case creation)
```

TIMEOUT is terminal. A Run whose UserRuns are all DONE/TIMEOUT closes as DONE.
A Run with at least one FAILED UserRun closes as FAILED.

## Occurrence quota

`maxOccurrenceCount` counts **slots**, not executions. SKIPPED runs (overlap with an active
run) consume an occurrence — without this, overlapping slots would allow the prompt to
execute beyond its intended temporal window.

The count is scoped to `scheduledFor >= planning.startDate` so that changing the start date
resets the quota for the new planning window.

## Crash recovery

All recovery is passive — no dedicated recovery process, no manual intervention.
Each mechanism fires automatically on the next tick.

| Crash window | Stuck state | Recovery mechanism | Delay |
|---|---|---|---|
| Between `runRepository.insert()` and `runCatching { executor.materialize() }` | Run CLAIMED, no UserRuns created | `recoverOrphanedClaimedRuns` marks FAILED after `ORPHAN_THRESHOLD` (5 min) | ~5 min |
| Inside `materialize()` (transactional) | Run CLAIMED (transaction rolled back), no UserRuns | Inline `runCatching` marks FAILED immediately if instance alive; otherwise same as above | Immediate or ~5 min |
| Between `materialize()` and `markTerminal()` | UserRun RUNNING with expired lease | `claimBatch` reclaims on lease expiry — new Case created (at-least-once) | `leaseMinutes` |
| Between last `markTerminal()` and Run closure | Run RUNNING, all UserRuns terminal | `recoverOrphanedRunningRuns` closes Run as DONE or FAILED on next tick | Next claim tick |

### Delivery guarantee

UserRun execution is **at-least-once**: if an instance crashes after creating a Case but
before `markTerminal`, the lease expires and a subsequent `claimBatch` creates a second
Case for the same user. This is acceptable for the scheduled-prompt use case (duplicate
conversation, no data corruption). Exactly-once would require a UNIQUE constraint on Case
keyed by `(runId, userId)`.

### Invariant: `leaseMinutes * 60 > launchTimeoutSeconds`

The lease must outlive the launch timeout. A shorter lease allows UserRuns to be reclaimed
before `monitorLaunch` completes, causing double execution within the same slot.
Enforced at startup via `require()` in `SchedulerScanner.logStartup()`.

## Consumer-loop watchdog

`SchedulerScanner.tickWatchdog` fires on the same interval as `tickClaim`. It calls
`ScheduledPromptExecutor.isRunning()` and, if the consumer loop has died unexpectedly
(e.g. due to an uncaught exception escaping the scope), calls `ScheduledPromptExecutor.restart()`
to recreate the `CoroutineScope` and relaunch the producer + worker pool. This ensures
Phase B resumes automatically without operator intervention.

## `updateStatus` guard

`ScheduledPromptRunNodeNeo4jRepository.updateStatus` only writes when the Run is not already
in a terminal status (`DONE` or `FAILED`). This prevents concurrent calls to
`recoverOrphanedRunningRuns` across instances from overwriting a `finishedAt` already set
by a previous invocation.
