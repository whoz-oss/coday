# AgentOS — Spring Boot 4 / Jackson 3 Migration: Outcome

Issue #1588. Complements the original study [`boot4-jackson3-migration.md`](boot4-jackson3-migration.md).

Versions: Spring Boot 4.2.0, Spring AI 2.1.0, Spring Cloud 2026.0.0, Jackson 3.2.3. The migration was first done on
Boot 4.1.2 / Spring AI 2.0.2, then moved to 4.2.0 / 2.1.0 (Spring AI 2.1 is built on Boot 4.2); the findings below
were made on 2.0.2 and still hold on 2.1.0 unless stated otherwise.

## Decisions

- **Single PR, full Jackson 3 (option A)**. The 4-phase plan could not work: Spring AI 1.x does not run on Boot 4,
  and Spring AI 2 itself depends on Jackson 3 (`tools.jackson.core:jackson-databind`). The SDK exposes Jackson 3
  types (`JsonNode`, `StandardTool`, `ToolPlugin`): **breaking for external plugins**, which must be recompiled.
- **Spring AI 2.** OpenAI and Anthropic now run on the official vendor SDKs (`OpenAIClient`, `AnthropicClient`);
  models are built through `XxxChatModel.builder()` with connection settings carried by `XxxChatOptions`.

## Behaviour changes found and handled

| Area | Change | Handling |
|---|---|---|
| Tool loop | Spring AI 2 models never execute tools; `ChatClient` installs a `ToolCallingAdvisor` running its own loop. | `UsageTrackingChatModel` keeps owning the loop (per-round accounting, cost gate **before** each tool) and builds its `ChatClient` with an advisor that never executes (`UsageTrackingChatModel.chatClient()`). Without accounting, the default advisor executes tools. Both loops run tools through the same `RoundAwareToolCallingManager` (round recorded on each tool request) over `agentToolCallingManager()` (undeclared tools answered with a failed result). |
| Tool calling manager | Spring AI 2.0.1 only consults the `ToolCallbackResolver` for tools absent from the request when `resolutionFallbackEnabled` is on, and 2.0 caps a turn at 40 calls per tool and 150 in total (throwing past them). | `agentToolCallingManager()` enables the fallback (its resolver only ever returns the failing `UnknownToolCallback`) and lifts both caps: AgentOS bounds a run itself (tool round limit, cost guard). |
| Streamed Anthropic tool calls | Spring AI 1.1.2 dropped all but the last tool call of a streamed Anthropic response in its own loop. | Fixed upstream in 2.0: every call runs. |
| HTTP hooks | The OpenAI SDK talks over OkHttp: Spring `RestClient` / `WebClient` hooks no longer run. | Requesty cache markers and provider cost capture are OkHttp interceptors only; the Spring hooks were removed. |
| Transcription base URL | Same `/v1` expectation as the chat models. | `TranscriptionModelFactory` normalises with `ChatModelFactory.toOpenAiSdkBaseUrl`. |
| Provider call timeout | Spring AI 2 gives the OpenAI and Anthropic SDK clients a 60 s call timeout when none is set. It covers the whole response, streaming included, so a long answer was cut (`OpenAIIoException: Stream failed`). Spring AI 1 had no limit. | `agentos.ai-provider.request-timeout` (`AGENTOS_AI_PROVIDER_REQUEST_TIMEOUT`), 10 minutes by default, 0 for no limit, applied to OpenAI, vLLM and Anthropic. Gemini and Ollama are not covered. |
| Kotlin delegation | `ChatModel.getOptions()` is a Java default method: `ChatModel by delegate` does not forward it, so `ChatClient` silently dropped the tool callbacks. | Explicit `getOptions()` override. |
| OpenAI base URL | The official SDK expects the base URL to end with `/v1` (Spring AI 1.x appended it). | `ChatModelFactory.toOpenAiSdkBaseUrl` normalises existing provider configurations. |
| Cost | Native usage types changed (`Optional` getters); reflection-based reading silently lost cache counts. | `CostCalculator` reads the portable `Usage.cacheRead/WriteInputTokens` (Spring AI 2.0) — no reflection. |
| Jackson 3 defaults | `FAIL_ON_UNKNOWN_PROPERTIES` off; `FAIL_ON_TRAILING_TOKENS` on; `asText()` throws on containers; source redacted in error messages. | Unknown tool arguments still rejected (`StandardTool`); tolerant intention parsing keeps trailing prose (`AgentIntentionGenerator`); `JsonNodeExtensions` read scalar nodes only. |
| Boot 4 config | `spring.jackson.serialization.write-dates-as-timestamps` no longer binds. | `spring.jackson.datatype.datetime.write-dates-as-timestamps`. |
| Spring Security 7 | `PermissionEvaluator` parameters are non-null, while SpEL legitimately passes `null` (platform scope). | Java interface `NullTolerantPermissionEvaluator`: `@Nullable` default `hasPermission` methods forward to the two checks the Kotlin evaluator implements. |
| `JsonNode` in Kotlin | `node.map { }` on a `JsonNode` compiles but does not iterate the children. | `node.values().map { }`. |

## Jackson 2 on the classpath

AgentOS code no longer references Jackson 2 (only `jackson-annotations`, shared by Jackson 3). Jackson 2 stays on the
runtime classpath transitively, aligned by the Boot BOM: vendor SDKs used by Spring AI 2 (OpenAI, Anthropic,
Google GenAI), embedded Neo4j, springdoc, Eureka. Removing it is out of AgentOS's control.

## Build guards

- `checkJacksonAlignment` (agentos-service, run by `check` and `bootJar`) fails when the catalog `jackson` version,
  which the SDK and the plugins compile against, differs from the one the service resolves. That is not always the Boot
  BOM's: swagger-core 3.0.0, through springdoc 3.2.1, asks for Jackson 3.2.3 (on Boot 4.1.2 that was above the BOM's
  3.1.7), and Gradle keeps the highest version. The catalog follows what the service actually runs on.
- springdoc is on the 3.2.1 release (the snapshot and its repository are gone).
- The `spring-security-crypto` catalog entry (pinned to Boot 3's 6.5.7, used by no build) was removed.

## Provider coverage

`CostCalculatorWireSpec` and `AgentSimpleMalformedToolCallWireSpec` run the real Spring AI 2 OpenAI and Anthropic
adapters against a loopback stub (blocking and streaming). vLLM goes through the OpenAI adapter. A manual check with
real keys against OpenAI, Anthropic, vLLM, Gemini and Ollama is still to be done on the workstream integration build
before merging to master.

## For plugin authors

See the migration note in [`agentos-sdk/README.md`](../../agentos-sdk/README.md#migrating-a-plugin-to-sdk-400).
