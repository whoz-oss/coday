<div align="center">

<img src="apps/client/public/CODAY-Logo.png" alt="Coday Logo" width="200"/>

# Coday

**A lightweight agentic framework**

[![License](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Node](https://img.shields.io/badge/node-%3E%3D22-brightgreen.svg)](https://nodejs.org)

[Getting Started](docs/02-getting-started/installation.md) • [Strategy](strategy/STRATEGY.md) • [GitHub](https://github.com/whoz-oss/coday)

</div>

---

## What is Coday?

Coday is a **conversation-based agentic framework** that helps developers work with AI agents on existing projects. It provides natural language interaction with AI through a web interface, supporting multiple AI providers (OpenAI, Anthropic, etc.) and extensive customization.

### Key Features

✨ **Web Interface** - Modern browser-based interface with rich formatting  
🤖 **Custom Agents** - Define specialized agents for your project's needs  
🔌 **Provider Agnostic** - OpenAI, Anthropic, or any compatible AI provider  
🛠️ **Extensible Tools** - Built-in tools plus MCP (Model Context Protocol) integrations  
💾 **Memory System** - Persistent context and knowledge across conversations  
📁 **Namespaces** - Shared scopes of work for users and agents: agents, tools, files, memory and cases

## Quick Start

### Prerequisites

- Node.js 22+
- Java 25+
- An API key of Anthropic, OpenAI or Requesty (asked by the setup wizard)

### Launch Coday

```bash
  npx --yes @whoz-oss/coday-web
```

This command will:
1. Download the latest version (if needed)
2. Start the web server and AgentOS
3. Open your browser at `http://localhost:3000/welcome`: the setup wizard on a first run, then your personal namespace

**📖 For detailed setup instructions**, see [Installation Guide](docs/02-getting-started/installation.md).

## Documentation

- [Installation](docs/02-getting-started/installation.md)
- [Launching Coday](docs/02-getting-started/launching.md)
- [Troubleshooting](docs/troubleshooting.md)
- [Strategy](strategy/STRATEGY.md): why and how Coday is built (product, UX, code)
- [AgentOS](agentos/README.md): the backend, its plugins and configuration

### Contributing

We welcome contributions! Please see:
- [Development Workflow](docs/DEV_WORKFLOW.md) - Contribution guidelines
- [Workstream Workflow](docs/WORKSTREAM_WORKFLOW.md) - Multi-issue delivery lanes

### Release Process

Releases are automated via GitHub Actions based on conventional commits. See [Release Pipeline](docs/RELEASE_PIPELINE.md) for details.

## Supported AI Providers

- ✅ OpenAI (GPT-4, GPT-4o, etc.)
- ✅ Anthropic (Claude 3.5 Sonnet, etc.)
- ✅ Any OpenAI-compatible API

## License

MIT License - see [LICENSE](LICENSE) file for details.

