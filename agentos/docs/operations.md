# Operations

What an operator needs to run, check, back up and restore an AgentOS instance. Configuration reference:
[running.md](running.md), [usage-and-cost-limits.md](usage-and-cost-limits.md), [file-exchange.md](file-exchange.md).

## Running the container

The image is built from `agentos-service/Dockerfile` with the `agentos/` directory as build context:

```bash
docker build -f agentos/agentos-service/Dockerfile -t agentos-service:latest agentos
```

The service runs as the non-root user `10001:10001`, listens on port `8124` and ships the default plugins in
`/app/plugins`. `docker-compose.yml` runs it with an optional standalone Neo4j server next to it.

| Variable | Required | Purpose |
|---|---|---|
| `AGENTOS_SECURITY_GATEWAY_TOKEN` | yes | Shared secret of the gateway that authenticates the callers, at least 32 characters. The image runs in `auth` mode (`AGENTOS_SECURITY_MODE=auth`, `AGENTOS_SERVER_ADDRESS=0.0.0.0`): without the token the service refuses to start, and it cannot fall back to `local` mode, which only starts on a loopback address. |
| `AGENTOS_ENCRYPTION_KEY`, `AGENTOS_ENCRYPTION_SALT` | yes, in practice | Encryption of stored secrets: a random key of at least 32 characters (`openssl rand -base64 32`) and a hex salt (`openssl rand -hex 16`). Both `NONE` stores secrets in clear text, for a trial only, and logs a warning at startup; it is also what the shipped `application.yml` uses when the variables are unset. The compose file makes a decision mandatory. |
| `AGENTOS_BOOTSTRAP_ADMIN_EXTERNAL_ID` | first start | Identity (the email the gateway sends) of the administrator created when the database is empty. |
| `SPRING_AI_ANTHROPIC_API_KEY`, `SPRING_AI_OPENAI_API_KEY` | as needed | Provider keys, when not configured through the API. |
| `AGENTOS_PERSISTENCE_MODE` | no | `embedded-neo4j` (default, database in the data volume) or `neo4j` (server, with `NEO4J_URI`, `NEO4J_USERNAME`, `NEO4J_PASSWORD` and the `neo4j` profile). |

The image sets `AGENTOS_PERSISTENCE_DATA_DIR=/app/data/database` and `AGENTOS_EXCHANGE_MOUNT_ROOT=/app/data/exchange`:
mount one persistent volume on `/app/data` and both are covered. Publish the port on a loopback or private address and
reach it through the gateway only.

To add plugins, build an image `FROM` this one that copies their JARs into `/app/plugins`; a bind mount on that
directory would hide the default plugins.

`agentos/scripts/verify-container.sh` builds the image and checks the port, the health check, the user id, the plugins
and the refusal to start without a token. CI runs it when the Dockerfile or the configuration it depends on changes.

## Health

`GET /management/health` is the probe of the image (`HEALTHCHECK`) and of the Coday launcher. It needs no credentials
and answers `{"status":"UP"}` once the service is ready. With the `docker` profile (`SPRING_PROFILES_ACTIVE=docker`, as
in `docker-compose.yml`), `/management/health/liveness` and `/management/health/readiness` are available too.

The other management endpoints (`info`, `metrics`, `prometheus`, `scheduler`, `gitworkspaces`, `jolokia`) are
operator tools, not probes. Another change restricts them to administrators and can serve them on a separate loopback
port; this section will say how once it lands. Until then, do not publish the service port beyond the gateway.

## Backup and restore

AgentOS keeps two kinds of state, and they refer to each other (cases point to their files): **back them up at the
same point in time**, and restore them together.

1. the graph database (users, namespaces, cases and their events, configuration);
2. the exchange directory, `agentos.exchange.mount-root` (case documents, namespace and project files, internal
   Git repositories and worktrees).

Keep `AGENTOS_ENCRYPTION_KEY` and `AGENTOS_ENCRYPTION_SALT` in your secret store, **not** in the backup: a restored
database can only read its stored secrets with the key it was written with.

### Embedded Neo4j (default)

The database is the directory `<agentos.persistence.data-dir>/neo4j` (`/app/data/database/neo4j` in the image).

Backup:

1. Stop the service (`docker compose stop agentos-service`): the files are consistent only while the engine is down.
2. Copy the data directory and the exchange directory, or snapshot the volume that holds both (`/app/data` in the
   image). For a named volume:
   `docker run --rm -v agentos-data:/data -v "$PWD":/backup ubuntu tar czf /backup/agentos-data.tgz -C /data .`
3. Start the service again.

Restore: stop the service, replace the content of both directories with the backup (for the volume above:
`docker run --rm -v agentos-data:/data -v "$PWD":/backup ubuntu sh -c 'rm -rf /data/* && tar xzf /backup/agentos-data.tgz -C /data'`),
make sure the files belong to user `10001`, then start the service. Restore onto the same paths: Git worktrees record
absolute paths (see [git-workspaces.md](git-workspaces.md)).

### Neo4j server (`AGENTOS_PERSISTENCE_MODE=neo4j`)

Use the offline commands of Neo4j, with the database stopped. The community edition has no online backup.

```bash
# stop AgentOS first, then the Neo4j server (or the container), and run in its environment, on the same data volume:
neo4j-admin database dump neo4j --to-path=/backups
# restore:
neo4j-admin database load neo4j --from-path=/backups --overwrite-destination=true
```

With the compose file, run these in a one-off container of the `neo4j` service on the `neo4j-data` volume. Back up the
exchange directory at the same point in time, as above. Version-specific options are in the Neo4j operations manual
for the server version you run.

After a restore, check `GET /management/health`, then open a recent case and one of its files.

## Scheduler pause

The prompt scheduler can be paused on a live instance through the Actuator `scheduler` endpoint (present when
`agentos.prompt.scheduler.enabled` is `true`, its default). The `docker` profile of `docker-compose.yml` only exposes
`health`, `info`, `metrics` and `prometheus` over HTTP, so with that profile use JMX, or add `scheduler` to
`MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE`:

```bash
curl http://localhost:8124/management/scheduler
curl -X POST http://localhost:8124/management/scheduler/all \
  -H 'Content-Type: application/json' -d '{"pauseOrResumeAction": "pause"}'
```

The phase is `claim` (stop creating new runs), `consume` (stop starting the cases of claimed runs) or `all`; the action
is `pause` or `resume`. The pause is **in memory and per instance**: it is lost when the service restarts, and it does
not stop runs that are already going. The same operations exist over JMX (`org.springframework.boot:type=Endpoint,name=Scheduler`).
See [scheduled-prompt.md](scheduled-prompt.md) for what each phase does. The Git background work has its own pause
(`gitworkspaces`, see [git-workspaces.md](git-workspaces.md)).

## Global scheduler stop and write freeze

_To be written: another change will describe how to stop the scheduler and freeze writes for the whole instance, for
example around a backup or a migration._
