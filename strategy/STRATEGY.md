# Coday Strategy

The intent behind Coday, for the humans and agents who work on it. Read this first. When a choice is not covered
here or in the axis documents, follow the spirit of this page and say what you assumed.

## Purpose

AI agents can now do real work on existing projects, but only when they have the context, the tools and the
supervision they need. Coday gives them that. It treats agents as tool users working under light supervision, not
as extensions of manual work.

## What we build

- **AgentOS** is the backend. It runs agents for many users and many projects at once, with their rights, their
  configuration and their history, and it stays just as usable by one person on their own machine.
- **Coday** is the simple, self-contained wrapper of AgentOS. One command installs, starts and opens it, with nothing
  to set up beforehand. It adds no capability of its own: what agents can do lives in AgentOS.

## Our approach

- **Ride the models.** Models improve faster than any framework. We stay a thin layer that gives them context and
  tools, so each new model makes Coday better without rework.
- **Autonomy within guardrails.** We aim for agents that work on their own: we give them knowledge, tools and goals
  rather than scripted procedures. Their autonomy is bounded and observable: permissions, limits and confirmations
  frame what they may do, and a human can always see, stop or correct them. A capability becomes autonomous only once
  its guardrails exist.
- **Small composable pieces.** Agents, tools, integrations and plugins are small and focused, with clear boundaries.
  Capabilities come from combining them, not from bigger components.
- **Plain files and open standards.** Configuration and knowledge live in readable files (YAML, Markdown) and open
  protocols (MCP, OpenAPI). No lock-in to a model provider or a tool.
- **Visible work.** Everything an agent does is an event that a human can see, follow and stop.

## Trade-offs

When two good things conflict, we choose in this order:

| We prefer | over | even though |
|---|---|---|
| simple and explicit | clever and generic | it takes more lines |
| one way to do a thing | several options | some users want choices |
| a capability the model can use | logic coded in the framework | code feels more predictable |
| a capability in AgentOS | logic in the Coday wrapper | the wrapper would be quicker to change |
| one model for one user and for many | a local-only shortcut | local use needs a little more setup in the code |
| guardrails first, then autonomy | autonomy first, guardrails later | agents wait longer for new powers |
| a reversible decision now | a perfect design later | we may redo it |

## Non-goals

Coday is not an IDE, not a project management system, not a deployment platform. We do not build a feature that an
existing tool already does well: we integrate it.

## How to use these documents

| Document | Answers |
|---|---|
| `STRATEGY.md` (this page) | why we build, and how we choose |
| `product.md` | what we build: concepts and how features fit together |
| `ux.md` | how it feels to use |
| `code.md` | how we write code |

Rules:

1. A deeper document can add detail to a higher one, never contradict it.
2. If the strategy is silent or two rules conflict, do not decide silently: state the gap and your assumption in your
   report or PR, and propose an amendment.
3. A rule a machine can check (lint, test, module boundary) belongs in the tooling, not in these documents.
4. When a rule stops being true, change or delete it in the same PR. An outdated rule does more harm than a missing
   one.
