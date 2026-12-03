---
name: agentos-backend
description: AgentOS backend work in agentos/ (Kotlin, Spring Boot 3, Spring AI, Spring Data Neo4j, PF4J plugins, OpenAPI contracts). Read before changing any Kotlin or AgentOS service code.
---

# AgentOS backend

Use this skill for any change under `agentos/`: Kotlin, Spring Boot 3, Spring AI, Spring Data Neo4j, and the PF4J
plugin system. Do not use it to change `apps/` or `libs/`: browser-side code belongs to the `angular-frontend`
skill.

## Read before coding

Open with `FILES` the documents that match the task, and follow them over this summary:

- `agentos/README.md` and `agentos/agentos-sdk/README.md`: modules and SDK usage
- `agentos/docs/architecture.md`: module structure and package maps (SDK vs service)
- `agentos/docs/code-style.md`: Kotlin conventions (`when` over `if`/`else if`, no early return mid-method)
- `agentos/docs/testing.md`: Kotest/MockK conventions and file naming (`*UnitSpec`, `*IntegrationSpec`)
- `agentos/docs/entity-framework.md`: entities, repositories, services, controllers, resources
- `agentos/docs/neo4j-persistence.md`: nodes, relationships, `@Query` conventions, persistence tests
- `agentos/docs/plugin-system.md`: PF4J plugins, filesystem configuration, credentials
- `agentos/docs/openapi-and-client.md`: OpenAPI annotation conventions
- Other topics in `agentos/docs/` (file exchange, config agent, git workspaces, usage and cost limits, scheduled
  prompts, delegation) when the task touches them

## Boundaries and conventions

- Two modules: `agentos-sdk` (plugin contract, domain models, HTTP API DTOs and `*Api` interfaces, no Spring) and
  `agentos-service` (Spring Boot application). Respect the SDK/service split: plugins depend on the SDK only.
- Domain entities are never exposed over HTTP: each controller maps to a resource/DTO, with Bean Validation on the
  DTO. Routing annotations live on the controller, never on the SDK interface.
- Persistence: one `*Node`, one Spring Data repository and one hand-written repository per entity, registered in
  `Neo4jPersistenceConfiguration`. Soft delete only, active-only filtering in every query.
- Cypher `@Query` strings use the Kotlin raw delimiter described in `neo4j-persistence.md`.
- KDoc: never write a slash followed by a star inside a KDoc (for example in a glob such as `agents/*`), Kotlin
  nests comments and the file stops compiling. Spell the glob differently or put it in backticks without it.
- Plugin tools are wrapped by implementing `ToolCallback` directly, never `MethodToolCallback`.

## OpenAPI and generated client

- The spec `agentos/openapi/agentos-openapi.yaml` is generated from the controllers and never edited by hand.
- The TypeScript client in `libs/agentos-api-client/src/lib/` is generated: never edit it, and mention that a
  frontend adaptation may be needed instead of doing it yourself.

## Tests

Write tests following the existing patterns only (Kotest `StringSpec`, MockK, `*UnitSpec` without Spring context,
`*IntegrationSpec` with the `test` profile). Never delete or weaken an existing test. You only write code and tests:
**never execute any build or test command** (CI compiles and runs the test suite).
