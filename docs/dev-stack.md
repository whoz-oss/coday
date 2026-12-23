# Dev stack

A **dev stack** is a full development Coday, started from the repository you are in: AgentOS, Factory and the Express
server, which serves the built Angular client and Factory cockpit, in ONE tmux session. It is what an agent (Playwrighty, Chromay, PM)
or a human uses to test a change in a real browser. It is started and stopped with `pnpm dev:stack` (`scripts/dev-stack.ts`).
The code that runs is the clone that holds the script: there is no option to point it at another repository, run the
command from the clone you want to test.

## The prefix is the identity

A stack is identified by its **prefix** and by nothing else.

- Give the prefix of your context: your branch or the issue you work on (`issue-2236`). Without `--prefix`, the current
  git branch is used (slashes become `-`); on a detached HEAD or outside git the command fails and asks for `--prefix`.
  The prefix actually used, and why, is printed on stderr.
- The session is `dev-<prefix>`; the prefix is lower-cased and reduced to `a-z 0-9 _ -`, 40 characters at most.
- **The same prefix takes over**: `up` for a prefix that already runs stops the previous stack of that prefix (the whole
  process tree), whatever clone it ran, then starts again with the code and the data of the clone you run it from. Only a session started by `dev:stack` is ever stopped;
  a `dev-<prefix>` tmux session made by hand is left untouched and the command fails.
- **A different prefix runs in parallel**, on its own block of ports.
- Data (database, files, plugins, logs) are kept **per prefix** in `<clone>/.coday-dev/stacks/<prefix>` (gitignored,
  removed with the clone): two prefixes never share a database. Relaunching a prefix from another clone takes over its
  session and uses that clone's data, not the previous clone's.
  `--fresh` deletes the data and the logs of the prefix before starting.

## Launch

```bash
pnpm dev:stack up --prefix <prefix> [--no-build] [--ttl 1h] [--fresh] [--agentos-data-dir <dir>]
```

It builds the JARs and the two front apps (`--no-build` reuses what is already built, useful to restart; it fails
clearly if a front build or the dev dataset JAR is missing), picks the first free port block,
starts the three services, waits until each answers (Express must also serve `/` and `/factory/`), prints ONE JSON line on stdout and exits; the stack keeps running.
Progress goes to stderr (`[dev-stack] ...`). With a cold build it takes about 2 minutes, a few seconds with the Nx
cache, then about 1 more minute for the services to start.

**Running on a specific AgentOS database.** By default each prefix has its own empty database. To test against an
existing one, for instance a copy of a real database, pass `--agentos-data-dir <dir>` (resolved against the current
directory): AgentOS then uses it as its database (`AGENTOS_PERSISTENCE_DATA_DIR`), while its files and everything else stay in
the stack root. The database must not be open by another AgentOS, because Neo4j locks its store: use a copy, or stop
the AgentOS that holds it. `--fresh` never deletes that directory (it only resets the files of the stack), and the JSON
reports the database in use as `agentosData`.

The first dev block (4000) is never taken: it stays for the IntelliJ compound and `pnpm web:serve:dev`, run by a human.
Other stacks start at 4010.

**No hot reload.** A stack runs no Angular dev server: Express serves the apps built by `up`, like a packaged
coday-web. (Nx tracks a running continuous task such as `client:serve` per clone, so two stacks of the same clone
could not both run one: the second only printed `Waiting for client:serve:development in another nx process` and
nothing listened.) After a change to the client or the cockpit, relaunch `up` with the same prefix: it takes the stack
over and the Nx cache keeps the build fast. Humans who need hot reload use the IntelliJ compound or `pnpm web:serve:dev`
on block 4000.

## The dev dataset

A stack starts with what a developer needs to work on this repository, so a new stack is usable at once:

- the namespace **Coday**, whose files are this clone (`configPath` = the repository root): its agents (`agents/`), its
  integrations, skills and `ai-models/` come from the files. `Archay` is its default agent, and the user of the stack
  administers it;
- the platform AI provider **requesty** (OpenAI API, `https://router.eu.requesty.ai`) and its models `BIG`
  (`policy/claude-sonnet`), `SMALL` and `default` (`policy/claude-haiku`);
- the placeholder email `john.doe@example.com` on the user of the stack, when it has none: the welcome page asks for an
  email as soon as the platform has a provider, and this is what lets a new stack skip that step. An email the user already
  has is never replaced. It is nobody's address (`example.com` is reserved by RFC 2606), and it can show as the author of
  the commits an agent of the stack makes on a host other than GitHub: set your own in the profile if that matters. The
  welcome page asks for no personal key either, because the platform provider has the key of the dataset.

The pieces are independent: one failing (or skipped, see below) does not prevent the others.

**Ready means applied.** The dataset is part of the health of AgentOS (`/management/health`, component `devDataset`):
it answers 503 until the dataset is applied, so `up` only says `ready` once it is, and `"dataset": true` in the JSON means
"applied", not "requested". If it failed, `up` stops waiting at once with `status: failed`, an error that names the dataset and
its reason, and the log to read (`logs/agentos.log`, `[DevDataset]` lines).

**Create-only.** It creates what is absent and never changes what exists, so what you changed in a stack that restarts on
its data stays as you left it. Each piece logs one `[DevDataset] ...` line in `logs/agentos.log`. Two consequences: a piece
you deleted comes back at the next start, and a changed key is not applied to the existing provider (edit the provider in
the UI, or relaunch with `--fresh`).

**The Requesty key.** The provider needs a key, which comes from the environment of the caller:
`CODAY_DEV_REQUESTY_API_KEY`. `up` says once whether it is set and never prints it. Without it the provider and its models
are skipped (a `WARN` in the log, naming the property and this variable), the rest of the dataset is created, and no agent
can call a model until you add a provider in the stack.

The key is **never on a command line**: a service window is started by a shell string given to `tmux`, visible in `ps`, and
the environment of a window is part of that string. So `up` writes the key to a file of the stack, mode `0600`
(`<stack root>/agentos/dev-dataset.properties`, one `agentos.dev-dataset.requesty-api-key=...` line, under `.coday-dev/`,
which is gitignored), and the window of AgentOS only gets the path of that file as a Spring Boot additional config location
(`SPRING_CONFIG_ADDITIONAL_LOCATION`; an additional location and not `SPRING_CONFIG_IMPORT`, because `application.yml`
already sets `spring.config.import`). Without a key the file is deleted, so a key you removed does not linger. **The key is
stored in plaintext**, in that file and then in the Neo4j of the stack: local mode runs with encryption `NONE`. A dev stack
is a throwaway of your machine, not a place for a production key.

**When it is off.** The dataset is on by default; the only way to have none is `--agentos-data-dir`: an existing database is
somebody's data and nothing is added to it. That is deliberate (one way to switch it off, no second option). `up` prints one
line (`dev dataset: on` or `off`, and why).

**How it is loaded.** The dataset is the test fixtures of `agentos-service`, a separate JAR
(`agentos/agentos-service/build/libs/agentos-service-test-fixtures.jar`, built by the Nx target `build-dev-dataset`, part
of `up`) that AgentOS loads next to its boot JAR (`java -Dloader.path=<fixtures> -cp <boot jar>
org.springframework.boot.loader.launch.PropertiesLauncher`). It is never part of the boot JAR nor of the packaged
coday-web: the Gradle task `checkBootJarHasNoDevDataset` opens the boot JAR after every `bootJar` (and in `check`) and fails
the build if it finds the dataset in it.

## The JSON line

```
{ "status": "ready" | "failed",
  "url": "http://localhost:<server>/",              the address to open (Express)
  "cockpitUrl": "http://localhost:<server>/factory/",
  "block": <base port>, "ports": { server, agentos, factory, bolt, marker },
  "session": "dev-<prefix>", "prefix": "<prefix>", "repo": "<repository dir>", "dataDir": "<clone>/.coday-dev/stacks/<prefix>",
  "agentosData": "<AgentOS database dir>",
  "dataset": true | false,                           the dev dataset is applied (ready implies it, see above)
  "security": "local",
  "windows": ["agentos","factory","server"],
  "logs": "<dataDir>/logs", "expiresAt": "<ISO>" | null,
  "stop": "pnpm dev:stack down --prefix '<prefix>'" }
```

On `failed` the JSON also has `failedService`, `log` and `error`; the session is left running for diagnosis (the ttl, or
`down`, cleans it). The JSON is the only source of the ports: open `url`, do not guess a port.

## Inspect

- tmux windows of the session `dev-<prefix>`: `agentos`, `factory`, `server` (plus `supervisor`).
  A crashed service keeps its window, so its last output stays readable: `tmux capture-pane -p -t dev-<prefix>:<window>`.
- Log files: `<clone>/.coday-dev/stacks/<prefix>/logs/<service>.log`.
- Ready signals: AgentOS `Started AgentOSApplication`, Express `Server is running on http://localhost:<port>`. If
  `failedService` is `server` while Express answers, the error names `client` or `cockpit`: that front build is
  missing or broken, rebuild without `--no-build`.

## Stop

```bash
pnpm dev:stack down --prefix <prefix>
```

`down` stops the whole process tree (up to 30 s: the embedded Neo4j needs time to close its store), then the session. It
answers `{"status":"stopped"}`, or `{"status":"absent"}` when there is no such stack. **Never use a bare
`tmux kill-session`**: it hangs up the terminals but leaves the JVMs running, with their ports and the database lock.

A stack stops by itself after its **TTL: 1 hour by default** (`--ttl 90m`, `--ttl 0` for never), which is enough for a
Playwright run. The TTL runs the same `down`.

## Identity and environment

A stack depends only on what the launcher decides, never on the process that started it.

- **Clean environment.** Every service window runs `env -i`: the command starts from an empty environment and receives
  only a short allowlist taken from the launcher (`PATH`, `HOME`, `USER`, `LOGNAME`, `SHELL`, `TMPDIR`, `LANG`, `LC_ALL`,
  `LC_CTYPE`, `TERM`, the `HTTP(S)_PROXY` / `NO_PROXY` variables in both cases; `INHERITED_ENV_ALLOWLIST` in
  `scripts/utils/dev-stack-helpers.ts`), then the variables the launcher sets itself, which win. Without it, a window
  inherits the environment of the tmux server, i.e. of whoever started it first: a running Coday AgentOS exports
  `AGENTOS_SECURITY_MODE=auth`, a gateway token and an encryption key, and a stack launched from it would silently run
  in `auth` mode, with Express (managed profile, `AGENTOS_URL` set) sending no `X-External-User-Id`.
- **Local mode.** AgentOS runs with `AGENTOS_SECURITY_MODE=local` and no encryption (`AGENTOS_ENCRYPTION_KEY=NONE`,
  `AGENTOS_ENCRYPTION_SALT=NONE`), Factory with `FACTORY_SECURITY_MODE=local`; both bind 127.0.0.1. Every caller is the OS
  user: the bootstrap creates it as super-admin and gets its personal namespace with the Coday agent, so the browser
  user has a working namespace without any setup. The JSON reports `"security": "local"`.
- A stack created before this change may hold a bootstrap admin of another identity, or data encrypted with a key that
  is not `NONE`: relaunch it with `--fresh`.

## Known benign log lines

Do not report these as problems: encryption not configured, SpringDoc enabled, `jdk.incubator.vector`, `sun.misc.Unsafe` /
JNA warnings, Nx `invalid name (// ...)` extension warnings, `Platform models catch-up waiting for an identity` (a dev
stack has no first-run identity yet).
