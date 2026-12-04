# Skills and agents

When to create an agent, when to create a skill, and how the two combine.

## Agent or skill?

An **agent** has instructions, a model and **integrations**. Integrations are the only way an agent reaches
external systems: files, HTTP APIs, MCP servers such as Playwright, Git, BASH... The credentials come from the Auth Settings bound
to those integrations.

A **skill** is a how-to: a name, a one-line description shown in the agent's catalogue, a markdown body and
optional text resources. An agent reads it on demand with `readSkill` and `readSkillResource`. A skill reaches an
agent only through the agent's `skillSelectors` (none by default, `["*"]` for every skill of the catalogue).

## What a skill can and cannot do

| A skill can | A skill cannot |
|---|---|
| Give a method, a checklist, a template, a reference or a convention | Bring an integration, a tool or a credential |
| Be shared by several agents | Run a script: files under `scripts/` are readable text, never executed |
| Be stored in the database or as `skills/<name>/SKILL.md` | Act on its own: only an agent that selects it can read it |

So a skill that says "look the company up in HubSpot, then browse its website" does nothing unless the agent that
reads it already holds a HubSpot integration and a browser integration.

## The recommended pattern

The agent holds the integrations, the skill carries the method.

- Start with one agent: its instructions hold the workflow and its integrations hold the tools.
- Extract a skill when several agents must share the same method, or when the method is long and only needed for
  some tasks: it then stays out of the prompt until an agent reads it.
- Every agent that selects the skill must itself hold the integrations the method uses.

## Worked example: HubSpot, web navigation and files

You want an assistant that researches a lead in HubSpot, browses the company website and writes a summary file.

1. **Create or reuse the integrations.** An `HTTP_API` integration for HubSpot, bound to an Auth Setting that
   holds the HubSpot token (see [HTTP API integration](http-api-integration.md) for its configuration), or an MCP
   server for HubSpot if one is configured. An `MCP_STDIO` integration for the Playwright MCP server. The built-in
   file exchange (`CASE_FILE_EXCHANGE`) needs no configuration.
2. **Create one agent.** Tick those integrations in the agent form and write the workflow in its instructions.
3. **Optionally, later, move the method into a skill** (for example `hubspot-lead-research`) and select it from
   each agent that needs it.

The resulting agent, as YAML (integration names are the names of the integration configs of the namespace):

```yaml
name: LeadResearcher
integrations:
  HUBSPOT: null
  PLAYWRIGHT: null
  CASE_FILE_EXCHANGE: null
skillSelectors:
  - hubspot-lead-research
```

A `null` value enables every tool of the integration; a list restricts the agent to those tool names.

## Asking Coday

The default `Coday` agent explains this and can propose the agent, and the skill if useful, through a
configuration card the user applies (see [Config agent](config-agent.md)). A `Coday` created before this
explanation was added keeps the instructions it was created with (see [Default agents](default-agents.md)).

## What will change with #1831

A skill will be able to declare the integrations or tools it requires, so that an agent missing one is reported
clearly. It will still not grant them: the agent's integrations and the user's rights stay authoritative. Until
then, check by hand that each agent selecting a skill holds what the method needs. Follow the work in
[#1831](https://github.com/whoz-oss/coday/issues/1831).

For the design details of skills, see [the skills study](../../docs/study/agentos-skills.md).
