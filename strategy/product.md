# Product

What Coday is made of, and how features must fit together. Concepts are shared by product, UX and code: one concept,
one name, one meaning everywhere.

## Concepts

| Concept | Meaning | Not to confuse with |
| --- | --- | --- |
| **Namespace** | A shared scope of work. Its members, users and agents, share what it holds: agents, tools, integrations, memory, files and cases. | a git repository (a namespace can cover several, or part of one) |
| **User** | A human, with personal rights, settings and credentials. | an actor (a user is one kind of actor) |
| **Actor** | Whoever acts in a case: a user or an agent. |  |
| **Case** | One piece of work: an ordered history of events between actors. A case can start sub-cases. | a task in a tracker |
| **Event** | An almost immutable fact that happened in a case: message, tool call, question, status change. The history is the list of events. | a log line |
| **Agent** | A model with instructions and tools, addressable by name (`@name`). | the model itself |
| **Tool** | One action an agent can call, with a clear input and output. |  |
| **Integration** | A set of tools and settings for one external system (GitHub, Jira, an MCP server). | a plugin (code that provides integrations or agents) |
| **Memory** | Knowledge kept across cases, at user or namespace level. | the history of a case |
| **Work environment** | A working directory where the tools of a case run (files, shell, Git, build). It is hosted by a runner; a case works in one at a time. | the Exchange (a case's documents), a project or sub-namespace (it has no members, memory or configuration of its own) |
| **Runner** | What hosts and builds work environments for one namespace, following its own recipe, and runs their tools. Its availability is its own. The central instance is the default runner. | the Git background worker, an AgentOS instance |
| **Recipe** | How a runner gets its work environments: one fixed directory, or built on demand (worktree, clone), with a maximum number. | the namespace configuration |
| **Workstream** | A multi-issue initiative delivered and reviewed together before reaching `master`. | a case |

Before adding a concept, check that none of these covers it. A new concept is added here first, with its name and
what it must not be confused with.

## Product rules

-   **The case is the unit of work.** Every agent activity happens in a case and leaves events in it. Nothing an agent
    does is hidden from the case history.
-   **The namespace is the boundary of sharing.** What is in a namespace is available to its members; what must be
    shared with others is shared on purpose, never by side effect.
-   **Multi-actor by design.** A case can have several users and several agents. Never assume a single user per case
    or per connection.
-   **Delegation is normal.** An agent can start sub-cases, synchronous or not.
-   **Scopes are layered.** Configuration and memory resolve from platform, to namespace, to user. Agent scope may later
    also be user or case: do not close that door.

## Feature coherence

A new feature must:

1.  Fit an existing concept or add one through this page.
2.  Work the same way for a human and for an agent when both can use it (for example, the same file space or the same API).
3.  Have one entry point per capability, not one per screen or per agent.

## Open questions

Known questions that no agent should settle alone: agent scoping beyond the namespace, routing to users as actors
(`ActorSelectedEvent`).
