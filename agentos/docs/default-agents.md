# Default agents

Every personal namespace (see `agentos.personal-namespace.enabled`) is created with two agents, both owned by the
namespace and deployed on it. Neither is a platform agent, so they never clash with an agent of the same name in
another namespace.

| Agent | Role | Model | Setting |
|---|---|---|---|
| `Coday` | The friendly default agent: welcomes the user, explains AgentOS, proposes configuration changes, delegates | `BIG` | `agentos.defaults.coday-agent.enabled` |
| `Searcher` | Read-only search sub-agent that `Coday` delegates wide searches to | `BIG` | `agentos.defaults.searcher-agent.enabled` |

Both are created by `CodayAgentSeeder` / `SearcherAgentSeeder` through `NamespaceAgentCreator`, when the namespace
is provisioned (`PersonalNamespaceProvisioner`), not at startup.

## Existence, not content

A seeder only acts when the namespace owns no agent of that name (case insensitive, a disabled one counts). An
agent the namespace already owns, ours or one a user made, belongs to the administrators of the namespace and is
never rewritten. Seeding is create-only: switching a setting back to `false` does not delete an agent already
created. Consequence: a change to the shipped instructions or integrations reaches new namespaces only.
For example, the shipped `Coday` instructions explain agent vs skill (see
[Skills and agents](skills-and-agents.md)), but an existing `Coday` keeps the instructions it was created with.

## Why a search sub-agent

When `Coday` has to find something, the listing, reading and dead ends of the search would fill its own context.
`Coday` delegates it instead (`DELEGATE__delegate`): the search runs in a sub-case of `Searcher`, and only the last
message of that sub-case, the report, comes back. This is the same pattern as the Explore agent of Claude Code, the
`explore` sub-agent of OpenCode and the `delegate_task` of Hermes.

`Searcher` is read-only by construction, not by instruction. Its integrations list only the tools that read and
search (`listFiles`, `readFile`, `readDocument`, `readSpreadsheet`, `readAsImage`, `searchFiles`) in the files of the
conversation (`CASE_FILE_EXCHANGE`) and the shared folder of the namespace (`NAMESPACE_FILE_EXCHANGE`), and
`AGENTOS_CONFIG` limited to `read`. It has no `subAgents`: delegation stops at one level on this path.

## What the delegation tool does for the model

- Does not list the agents itself: the run's instructions do, once, in an `## Available Agents` section that the
  REDIRECT tool shares (see [Agents a run can hand work to](#agents-a-run-can-hand-work-to)).
- Returns, per delegation, the last message of the sub-agent, in full. The delegating agent can resume the
  sub-case through its `subCaseId`.
- Accepts at most 10 delegations per call.
- Teaches the model how to write a task (it stands alone, never hands over the understanding), when to fan out
  and when to read itself, when to resume a sub-case and when to start a new one, and to check a result before
  reporting work as done.

Only the **last message** of the sub-case comes back, so the instructions of an agent that others delegate to must
say that the whole report goes in its last message (`Searcher` does).

`Coday` is created with `subAgents: ["*"]`: it can delegate to every agent it can reach.

## Agents a run can hand work to

Every agent that the run can reach through `DELEGATE__delegate` or a `REDIRECT` tool is listed once, in an
`## Available Agents` section of the run's instructions, after the skills, one line per agent, sorted by name (stable
prompt prefix):

```
- Searcher: Finds where things are in the files and reports paths. (integrations: CASE_FILE_EXCHANGE [listFiles, readFile, searchFiles])
```

- The description is the agent's `description`, on one line, cut after a whole word beyond 1,536 characters. Write a
  useful one, a sentence or two that says what the agent does and when to use it, on any agent that others may
  delegate or redirect to: it is sent on every model call of those agents.
- The integrations are those the agent's configuration names, with the tools when the agent is restricted to some of
  them. Those every agent gets (auto-granted integrations, the default file exchange) are not repeated on each line,
  so an agent that names none shows none.
- The delegating agent itself is marked `(you)` when its selectors reach it: delegating to itself starts a copy that
  does not see the conversation.
- When both tools are granted, an agent only one of them reaches says which (`[only via DELEGATE__delegate]`).
- A namespace agent shadows a platform agent of the same name, as when it runs: the line describes the namespace one.

The tools still hold their agents, to check the name a call gives, but their descriptions and schemas name none, so
editing an agent's description changes the instructions but not the tool definitions, which come first in the
provider's prompt cache. A name that differs from an agent's only in case resolves to that agent; any other name
outside the tool's agents is refused with the names it accepts. Neither the agents' tools nor their skills reach the
delegating agent: a sub-agent resolves its own instructions, skills and tools when its sub-case starts. Above 60,000
characters (about 15,000 tokens) the section is logged as a warning, and nothing is cut.

A `Coday` created before this section existed keeps the sentence of its instructions that sends the model to the
delegation tool for the list; the tool's description points on to the section.
