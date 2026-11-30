# AgentOS Google Workspace plugin

Curated, default-deny Drive, Calendar and Gmail tools: read-only, plus two opt-in writes (a Gmail draft, never sent;
a Calendar event inviting only allowed domains).

See [governance documentation](../docs/google-workspace-governance.md) for the exact policy,
capability limits, native OAuth configuration, bypass caveats and deployment steps.

Requires the updated AgentOS service and the deployed `agentos-http-plugin` dependency.
Build and test with Java 25: `../gradlew clean build` from this directory.
