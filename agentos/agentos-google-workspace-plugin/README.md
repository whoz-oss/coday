# AgentOS Google Workspace plugin

Curated, default-deny Drive, Calendar and Gmail tools: read-only, plus opt-in writes (a Gmail draft, never sent;
a Calendar event inviting only allowed domains; a Drive upload, and the update of the files the same integration uploaded).
Each service goes through its Google MCP server or the REST API, as the server connection policy decides
(`service-endpoints`); Drive uploads always use REST.

See [governance documentation](../docs/google-workspace-governance.md) for the exact policy,
capability limits, native OAuth configuration, bypass caveats and deployment steps, and the
[setup guide](../docs/google-workspace-setup.md) for the Google Cloud and Admin console steps.

Requires the updated AgentOS service and the deployed `agentos-http-plugin` dependency.
Build and test with Java 25: `../gradlew clean build` from this directory.
