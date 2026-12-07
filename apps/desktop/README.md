# Coday Desktop

Electron-based desktop application for Coday. It starts the same stack as
`pnpm dlx @whoz-oss/coday-web` and shows it in a native window.

## Overview

Coday Desktop provides a native desktop experience by:
- Launching `@whoz-oss/coday-web` as a child process (no terminal needed)
- Showing the web interface in an Electron window (first run: the setup wizard at `/welcome`, then the app)
- Stopping the whole process tree (launcher, server, AgentOS and Factory JVMs) when the app quits

### How the server is launched

- Command: `pnpm dlx @whoz-oss/coday-web@<app version>`, with `npx --yes` as fallback when pnpm is not found.
- Version: a packaged app pins the exact version it was built with (`app.getVersion()`), so an installer never starts
  another build's server. Set `CODAY_WEB_VERSION` (exact version or dist-tag, e.g. `workstream-forge`) to override.
  An unpackaged run (`nx serve desktop`) uses the unpinned package.
- Port: the Express server listens on the fixed port **3000** (the prod block of the port scheme, same as
  `npx @whoz-oss/coday-web`; AgentOS 3005, Factory 3006, Bolt 3007, see `apps/web/README.md`). The server runs in its
  managed mode (one process, no TTY).
- AI provider keys are entered in the web wizard, the app has no preferences window of its own.

### Prerequisites and installer

The macOS `.pkg` installs what is missing: Homebrew, Node.js (22+, installs `node@26`), pnpm 10, Java 25 (Temurin),
ripgrep, uv and tmux. The log of the installation is `/tmp/coday-postinstall.log`.

The installer of a workstream build (e.g. `forge`) is attached to the GitHub prerelease `workstream-<slug>-<n>` as
`Coday-0.0.0-workstream-<slug>.<n>.pkg` (see `docs/WORKSTREAM_WORKFLOW.md`).

### Windows

The Windows installer is `Coday-Setup-<version>.exe` (NSIS, x64, per-user install: no administrator prompt), attached
to the same GitHub prerelease. It is **not code-signed**: Windows SmartScreen shows a warning on first launch (click
"More info", then "Run anyway").

Unlike the macOS `.pkg`, it installs no prerequisite. Install them yourself before the first launch:

```powershell
winget install OpenJS.NodeJS.LTS              # Node.js 22+
npm i -g pnpm@10                              # pnpm (npx is used as fallback)
winget install EclipseAdoptium.Temurin.25.JDK # Java 25: the setup wizard waits for it
```

The app starts the server without a console window and stops the whole process tree (launcher, node server, AgentOS and
Factory JVMs) on exit with `taskkill /T /F`.

## Development

### Prerequisites

- Node.js and pnpm installed
- Electron dependencies installed

### Running Locally

```bash
# From the project root
pnpm nx serve desktop
```

This will:
1. Build the Electron main and preload scripts
2. Start the application with Electron

### Building

```bash
# Build the application
pnpm nx build-all desktop

# Package for current platform (unpacked)
pnpm nx package desktop

# Package for distribution (installers)
pnpm nx package-dist desktop

# Windows installer (NSIS, x64), from a Windows host
pnpm nx package-win desktop
```

`build-all` uses `scripts/prepare-dist.mjs` (plain Node) instead of `rm`/`mkdir`/`cp`, so it also works on Windows.

## Architecture

The desktop app consists of:

1. **Main Process** (`src/main.ts`):
   - Manages the Electron application lifecycle
   - Locates node and pnpm (or npx) and starts the Coday web server as a child process, in its own process group
   - Creates and manages the browser window
   - Handles cleanup on application exit (SIGTERM to the whole process group; `taskkill /T /F` on Windows)
   - Comprehensive logging to file for troubleshooting
   - Intercepts reload attempts to prevent navigation errors

2. **Preload Script** (`src/preload.ts`):
   - Runs in privileged context before web content loads
   - Exposes safe APIs to the renderer via contextBridge
   - Provides storage API for persistent preferences
   - Provides logs API for accessing log files

3. **Dependencies**:
   - `@whoz-oss/coday-web`: the web interface and server, downloaded at launch (`pnpm dlx`), not bundled
   - `electron`: Desktop application framework
   - `electron-builder`: Build and packaging tool

## Packaging

The app uses `electron-builder` for creating distributable packages:

- **macOS**: DMG and ZIP archives
- **Windows**: NSIS installer, x64 only (unsigned)
- **Linux**: AppImage and Debian package

Configuration is in `package.json` under the `build` key.

## Port

The desktop app always uses port 3000 for the web server. If it is taken, the app shows a "port already in use"
error: close the other application (or a leftover Coday process) and restart. The desktop app and a terminal
`coday-web` use the same ports, so only one of them can run at a time.

## Logging

The desktop app includes comprehensive logging to help troubleshoot issues:

- **Log Location**:
  - macOS: `~/Library/Application Support/Coday/coday-desktop.log`
  - Linux: `~/.config/Coday/coday-desktop.log`
  - Windows: `%APPDATA%\Coday\coday-desktop.log`

- **What's Logged**: Startup, server output, navigation events, errors, and shutdown

See [LOGGING.md](./LOGGING.md) for detailed information.

## Window Lifecycle (macOS)

The desktop app follows standard macOS behavior for window management:
- **Closing the window** (Cmd+W or red X) hides it instead of destroying it
- **Clicking the dock icon** shows the hidden window instantly
- **Quitting the app** (Cmd+Q) properly stops the server and exits
- **Server health checks** ensure the server is running when recreating windows

This provides a native macOS experience and prevents the "blank page" issue when reopening.

## Reload Behavior

The desktop app handles page reloads (Cmd+R / F5) specially:
- Intercepts reload attempts to always reload from the root URL
- Prevents "Something went wrong" errors from appearing
- Automatically recovers from failed page loads
- Blocks navigation away from the Coday server

This ensures a smooth experience even when reloading from deep routes.

## Environment Variables

- `NODE_ENV=development`: Enables DevTools
- `CODAY_WEB_VERSION`: version or dist-tag of `@whoz-oss/coday-web` to run instead of the pinned one
- `PORT`: Server port (set automatically by the desktop app)

## Troubleshooting

### App Won't Start

1. Check the log file for error messages
2. Ensure Node.js 22+ is installed and accessible
3. Verify pnpm is available: `pnpm --version` (or npx: `npx --version`)

### "Something Went Wrong" Error

This should no longer occur with the reload fix. If you see this:
1. Check the logs for details
2. Try quitting and restarting the app

### Server Issues

The logs will show:
- Node.js and pnpm/npx paths being used
- The launched spec (e.g. `pnpm dlx @whoz-oss/coday-web@0.0.0-workstream-forge.12`)
- Server startup output
- Any server errors

Use `tail -f ~/Library/Application\ Support/Coday/coday-desktop.log` to easily access and monitor logs.

## Updates

The app proposes newer installers of its own channel, so there is no need to browse the GitHub release page:

- **Menu entry**: `Coday → Check for Updates…` on macOS, `File → Check for Updates…` on Windows. A manual check always
  reports a result (update available, up to date, or the error).
- **Automatic check**: once per launch, about 5 seconds after the main window is shown. It is silent unless an update
  is found.
- **Channel**: a workstream build (`0.0.0-workstream-<slug>.<n>`) only sees the releases `workstream-<slug>-<m>` of
  the same workstream with `m > n`; a stable build (`X.Y.Z`) only sees `release/X.Y.Z` releases with a higher version.
- **Availability**: a release is proposed only when it carries the installer of the platform
  (`Coday-<version>.pkg` on macOS, `Coday-Setup-<version>.exe` on Windows). CI attaches it after the npm package the
  new app pins is published, so a release still being built is never proposed.
- **Install**: on `Download and Install`, the installer is downloaded to the Downloads folder, opened, and the app
  quits so the installer can replace it.
- Unpackaged runs (`nx serve desktop`) and Linux make no check. The GitHub API is called unauthenticated (60
  requests per hour per IP), which is plenty for one check per launch.

## Future Enhancements

Potential features to add:
- Menu bar integration
- System tray support
- Native notifications
- Custom protocol handlers
- Window state persistence
