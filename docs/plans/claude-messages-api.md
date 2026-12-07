# Call Claude via Requesty through the Messages API

Branch: `work/forge/claude-messages-api` → base `work/forge/openai-responses-api` (#2020)
Side: **AgentOS backend only**. No UI, OpenAPI or data migration.

## Expected outcome

Claude models reached through Requesty are called through Anthropic's Messages API, `POST <baseUrl>/v1/messages`,
instead of `/v1/chat/completions`. Messages, tools, images, cost, caching, Stop and errors behave as before. In
addition, the thinking of a model is sent back to it with the results of its tool calls, in the run and in the
next turns.

Why: chat completions cannot carry the thinking, and the Responses API ignores the cache markers (see
`openai-responses-api.md`). Without its thinking, the next turn of a Claude conversation rewrites most of its cache.

## Which API is used

| Call | API |
|---|---|
| Requesty, Claude models (name matching `agentos.requesty.prompt-cache.model-pattern`) | Messages |
| Requesty, GPT, Gemini and any other model; OpenAI (`api.openai.com`) | Responses |
| Any other OpenAI-compatible host, vLLM | chat completions |
| Providers of type `Anthropic` | Spring AI's `AnthropicChatModel`, untouched |

The default pattern is `(?i)claude|anthropic`, which also covers the policies named after them.
`AGENTOS_REQUESTY_MESSAGES_ENABLED=false` brings Claude via Requesty back to chat completions, with the same markers.

## What was measured on Requesty EU (2026-12-07)

- `max_tokens` is required: without it the router answers 200 with an empty content.
- Next user turn after a tool loop of 3 to 4 rounds, tokens read from / written to the cache, thinking kept vs removed:
  Haiku 15,119 / 250 vs 8,309 / 6,335, Sonnet 14,613 / 174 vs 8,309 / 6,327, Opus 14,633 / 224 vs 8,306 / 6,416.
  That Opus call cost $0.0041 kept, $0.0338 removed.
- Both cache durations work, 5 minutes and 1 hour.
- `thinking: disabled` is honoured by Haiku only. `temperature` is accepted but seems ignored.
- Efforts low, medium, high, xhigh and max are all accepted. A signature with an empty text is enough to send a
  thinking block back, so `display: omitted` is asked: it is never shown.
- Consecutive messages of one role, a first assistant message and a tool history without tools are accepted. Blank
  text blocks are a 400. In a stream, the `index` inside `content_block` is always 0: blocks are keyed on the event's.

## Design

- `HttpChatModel` (HTTP, options, retries, tool loop, observation) takes a `WireFormat`: path, headers, body, whether a
  body holds reasoning, a reader per answer. `MessagesWireFormat` and `ResponsesWireFormat` are its two implementations.
- `AnthropicMessagesMapping.kt`: request body, stream events, thinking. Every content is an array of blocks, marked or
  not, so that the `cache_control` markers (system block, last block of the last message, `ttl` 1h for EXTENDED, with
  `requesty.auto_cache` false) are all that changes in a message from one request to the next.
- `RecordedReasoning`: one metadata key and one envelope `{"model":…,"items":[…]}` for both APIs, each API unpacking
  only its own item types (`reasoning`; `thinking` and `redacted_thinking`): a value of one never reaches the other.
- Thinking refused (a signature that is not valid, or encrypted content when a policy fell back to GPT): the request is
  sent again without it, as for the Responses API.
- Tool arguments that are not a JSON object (an answer cut by the token limit) are sent as `{"invalid_json": "<text>"}`.

## Not done

- Reasoning of `ADVANCED` agents: they send no tool definitions, so there is none to send back.
- `tool_choice`, server tools, citations, and showing the thinking.
- `benchmarks/providers/agentos-model.mjs` still calls chat completions.
