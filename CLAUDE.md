# Coday Codebase Guidelines

Read `strategy/STRATEGY.md` first, then the axis documents of `strategy/` that match the task (`product.md`,
`ux.md`, `code.md`). Branches, commits and PRs: `docs/DEV_WORKFLOW.md`.

## Build & Test Commands
```
pnpm web:serve:dev                         # full dev stack
pnpm nx affected -t lint test              # lint and test affected projects
pnpm nx test <project>                     # tests of one project
pnpm nx run agentos-service:regenerate     # OpenAPI spec, then the TypeScript client
```

## Code Style
- **Formatting**: No semicolons, single quotes, 120 char line limit (Prettier)
- **Naming**: camelCase for variables and methods, PascalCase for types, kebab-case for TypeScript files
- Module-level guidelines live next to the code: `libs/*/GUIDELINES.md`, `apps/client/docs/`, `agentos/docs/`
