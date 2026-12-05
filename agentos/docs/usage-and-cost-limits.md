# Usage collection and cost confirmation

Agent execution now connects model pricing (#1305), usage persistence and aggregates (#1309), and configurable thresholds (#1301). It replaces the runtime portion of #1281 without introducing a second pricing or usage model.

## Platform switch

Usage tracking and cost confirmation are **enabled by default**, in every profile including
Whoz. Disable them explicitly at process startup:

```yaml
agentos:
  usage:
    enabled: false
```

The equivalent environment variable is `AGENTOS_USAGE_ENABLED=false`. Set it and restart
the service to disable the feature, for instance during an incident. This switch takes
precedence over every platform, namespace and case cost threshold.

The default lives in the shipped `application.yml`. The Kotlin class `UsageConfigProperties`
stays `false` in code, so a service built by hand (a unit test, for instance) is inert
unless it is given `enabled = true`, like `agentos.limits.run-cost-threshold`, which is
null in code and 2 in the yml.

When disabled, agent execution creates no `UsageAccumulator`, registers no live cost
session, and neither reads nor writes usage records. The chat model uses its native
tool execution without the usage wrapper; OpenAI-compatible requests do not opt into
stream usage reporting. Existing case and agent iteration settings are not changed by
this switch; AgentSimple's additional tool-round limit belongs to the usage wrapper
and only applies while it is enabled.

`GET /api/usage-configuration` reports the effective `enabled` value without accessing
usage storage. The UI waits for this value before fetching costs; when disabled it does
not load usage reports or poll live cost state. Usage and run-cost endpoints return
HTTP 503 while disabled. The ordinary conversation interrupt/kill controls remain
available. Historical usage records and configured thresholds are preserved.

The switch is read at startup, not dynamically. A restart interrupts in-flight runs
and loses uncommitted live usage; it does not transparently resume suspended calls.
After re-enabling, collection starts with new agent invocations; the disabled period
cannot be reconstructed from missing usage metadata.

Because it is on by default, the platform threshold of 2 applies out of the box: a run
asks for a confirmation once its known cost reaches it. Cost is a lower bound, or unknown,
for a model with no `pricing`, and AgentSimple's tool-round limit applies as well.

## Setup

1. Leave the platform switch on (it is by default), then configure model prices using the existing `AiModel.pricing` fields, per million tokens: input, output, cache read and cache write. Use one consistent currency across the platform. Historical records retain the estimate calculated when the call ran.
2. Configure `agentos.limits.run-cost-threshold` (environment variable `AGENTOS_LIMITS_RUN_COST_THRESHOLD`) or a namespace/case override. For a top-level case, resolution remains case → namespace → platform. A sub-case does not inherit: it has a threshold only when one is set on it explicitly, and otherwise its usage is covered by the thresholds of its ancestors (see below). The shipped platform default is **2**, in the platform's currency unit, so every deployment has a limit unless it says otherwise. To run without a platform limit, set the variable to an empty value (`AGENTOS_LIMITS_RUN_COST_THRESHOLD=`): the platform threshold is then `null`, and if the entire chain is unset the monetary gate is disabled while enabled usage tracking continues. A positive value enables the check at that threshold. `0` is a zero threshold and therefore stops for confirmation immediately; it does not disable the check. Negative values are unsupported and do not mean unlimited. Existing iteration guards remain independent.

   The default is written on a top-level case when the case is created (see below), so changing it never reaches an existing case, and a namespace or case that sets its own value keeps it. Like the rest of the monetary gate it does nothing when the platform switch has been turned off.
3. Deploy the matching SDK, service and generated API client/UI together. No additional Copilot provider configuration shape is introduced by this PR; prices and thresholds must be populated through the configuration introduced by the prerequisite PRs.

## Runtime behavior

When the platform switch is enabled, every provider request made through an agent's chat client is measured, including compression, structured responses and AgentSimple tool rounds. Anthropic and OpenAI-compatible native metadata provide separate cache counters. When a provider of type `OpenAI` (such as the Requesty gateway) reports the request's cost in its response (`usage.cost`, streaming included), that figure is stored instead of the estimate computed from `AiModel.pricing`; otherwise the estimate applies. Missing prices or unsupported native metadata keep cost unknown; available tokens are still retained. The UI reports a known lower bound alongside unknown usage, never a complete zero estimate.

A run's cost window begins at the latest human message in its case. Subsequent agent selections and redirects share that window. Child usage also contributes to ancestor windows, so delegating work cannot evade the parent threshold. A delegated sub-case has no threshold of its own unless one was set on it, so the top-level case's threshold covers the whole delegation tree: a run pauses on that case only, and one Continue there doubles the threshold for the whole tree. Sub-cases created before this rule keep the threshold copied at their creation.

Before another provider request or an automatic tool round, the runtime checks known cost against every applicable threshold. At or above a threshold it waits for an explicit user decision. **Continue doubles that case's threshold** and persists the absolute value; the suspended execution resumes without replaying its prompt or tools. A duplicate confirmation cannot double twice. If one response overshot more than twice the threshold, further doublings each require a separate confirmation. A threshold of zero requires an explicit positive edit before continuing. An explicit higher edit while paused is honored by the confirmation.

Stop interrupts the case and its active descendants and releases their cost waits. Stopping one child does not release an ancestor confirmation for its siblings. Time spent awaiting cost confirmation does not count against the delegation budget. Read permission permits monitoring; write permission is required to continue or stop. Each paused descendant is listed in the parent conversation. A child also displays the ancestor limits blocking its next request, without listing sibling pauses. Each listed limit requires read permission on its own case, and its Continue action requires write permission on that same case. If a blocking ancestor is not readable, the child shows a generic pause message without exposing the ancestor's identifier or costs. Stop from the child view still targets the child and requires write permission on the child.

These are estimates checked **between requests**, not a hard billing cap: a request already running, concurrent delegated calls or unknown prices can exceed the displayed threshold. The threshold is snapshotted for an active run; an edit is otherwise picked up by the next run. Monetary confirmation does not alter the separate iteration guards.

The same tracked chat client also bounds AgentSimple's automatic tool rounds with `agentos.limits.agent-max-iterations`. At that bound the model is asked once more, without running any tool, to summarize what it has done and what remains; its answer becomes the agent's message. The finished event carries `maxIterationsReached`: the conversation shows the stop with a Continue action, and a delegating agent receives the flag with the summary so it can resume the sub-case.

When usage tracking is enabled and no threshold applies to a run or its ancestors, a failed historical cost query does not prevent execution. Live usage is still collected and persisted, but the affected run-cost endpoint returns an unavailable error rather than an incomplete total. It can recover after the active session ends and historical queries succeed again. If any applicable threshold is configured, including zero, unavailable history still prevents execution so that the limit cannot be bypassed.

## Monitoring and persistence

- Each conversation displays the current run's known cost, threshold, live tokens, recorded conversation totals, and pending confirmations (including delegated work).
- Namespace **Usage** (tokens) and **Cost** (estimated costs) pages under Monitoring display persisted totals by agent and model over an inclusive UTC date range. Both still require the existing namespace-admin permission.
- Three **usage analytics dashboards** (#1984) give a visual view of the same persisted records, with headline figures and their trend against the previous period of the same length, a daily timeline, the token composition (input, output, cache) and leaderboards (the top 10, ranked by tokens or by cost, with the number of further entries). They are filtered by period (7, 30 or 90 days, or a custom inclusive UTC range of at most 366 days), agent, model, user and namespace; clicking a leaderboard row narrows the whole dashboard to it. Days are UTC. Costs keep the lower-bound rule: the known cost is shown with a `≥` prefix when some usage has no price, and `—` when nothing is priced, never `0`.
  - **Platform**, Admin > Monitoring > Usage analytics: `GET /api/usage-analytics/platform`, super-admin only, with the users and namespaces leaderboards.
  - **Namespace**, namespace settings > Monitoring > Analytics: `GET /api/usage-analytics/namespaces/{namespaceId}`, namespace admin (Namespace `WRITE`, the rule of the Usage and Cost pages), with the users leaderboard.
  - **User**, My profile > My usage (`/me/usage`): `GET /api/usage-analytics/me`, any authenticated user, always restricted to the caller's own records (the endpoint takes no user id), with the namespaces leaderboard; a namespace the caller cannot see is named *Other namespace*. A plain namespace member never sees the usage of other users.

  Like every usage endpoint they answer HTTP 503 when the platform switch is off, and the dashboards then say so without calling them. The existing Usage and Cost pages are unchanged.
- An `AgentFinishedEvent` carries the invocation's accumulated usage. Analytical records are written when the invocation finishes, including partial usage on interruption or provider failure. Priced and unpriced calls are grouped separately so unknown usage does not erase known costs. Namespace reports include completed writes; active usage is visible in the conversation panel.
- Reloading the browser can reconnect to the same live pause. A service restart loses in-flight execution and uncommitted live usage; it does not resume a suspended provider call. The next execution rebuilds its cost window from persisted records. Deployments with multiple service instances must route a case and its run-cost controls to the instance owning its runtime, as for the existing execution controls.

## Validation

Switch regressions cover the default and environment binding, disabled runs with explicit thresholds and unavailable analytics, native calls and tool execution in both modes, and disabled API/UI access.

Focused backend tests exercise native provider accounting, cache-only responses, cancellation, tool-round pausing, explicit doubling, simultaneous ancestor/child gates, independent child stop, and existing agent/case behavior. HTTP integration tests use real permissions and embedded Neo4j to verify read/write access, durable threshold doubling, duplicate rejection, and rebuilding known plus unknown consumption. Rendered Angular tests cover confirmation controls, stale requests, errors, date filters and existing case editing.
