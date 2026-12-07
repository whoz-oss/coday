# Call OpenAI and Requesty through the Responses API

Branch: `work/forge/openai-responses-api` → base `workstream/forge/master`
Side: **AgentOS backend only**. No UI, OpenAPI or data migration.

## Expected outcome

Models of OpenAI and Requesty providers are called through `POST /v1/responses` instead of `/v1/chat/completions`,
except Claude models via Requesty, which use Anthropic's Messages API (`claude-messages-api.md`).
Messages, tools, images, cost, caching, Stop and errors behave as before. In addition, the reasoning of a model is sent
back to it with the results of its tool calls, in the run and in the next turns.

Why: recent OpenAI models refuse function tools on chat completions while they reason, and the Responses API lets a
model go on from its reasoning. #1445 had an adapter for api.openai.com only; its mapping was the starting point.

## Which API is used

| Call | API |
|---|---|
| OpenAI (`api.openai.com` and its subdomains), whatever the model name | Responses |
| Requesty, GPT, Gemini and any model that is not Claude | Responses |
| Requesty, Claude models (the API name contains `claude` or `anthropic`, policies included) | Messages |
| Any other OpenAI-compatible host, vLLM | chat completions |

Claude via Requesty is called through Anthropic's Messages API instead, which suits it better. The measures below are
the reason it does not go to the Responses API: Requesty ignores the `cache_control` markers there, and its `auto_cache`
gives 5 minutes at most, not the 1 hour of the Extended cache. `agentos.requesty.prompt-cache.model-pattern` (default
`(?i)claude|anthropic`) decides which models are Claude. It is the same pattern that selects the models getting the
markers. Extend it for a policy whose name does not tell that it is backed by Claude.

`AGENTOS_OPENAI_RESPONSES_ENABLED=false` brings everything but Claude via Requesty back to chat completions.
`AGENTOS_OPENAI_RESPONSES_EXCLUDED_MODEL_PATTERN` does it for the models it matches.

## What was measured on Requesty EU (2026-12-07)

Models: `openai/gpt-6-luna`, `openai/gpt-6.1-terra`, `policy/claude-haiku`, `vertex/gemini-3.8-flash`.

- The `openai-responses/` prefix of Requesty's docs answers 404. The usual model names work.
- `cache_control` markers are ignored on `/v1/responses`, whatever their place. `requesty.auto_cache: true` caches as
  well as the markers do on chat completions, from the first request on, but only for 5 minutes: nothing tried gave
  one hour. This is why Claude via Requesty is not sent to the Responses API.
- A truncated answer has the status `incomplete` without `incomplete_details`.
- `usage.cost` and `input_tokens_details.cache_write_tokens` are in the last event of a stream.
- Reasoning sent back is verified: altered, or sent to another model family, it is a 400.
- Reasoning sent back in a run but missing from the next turn breaks the cached prefix. Second turn of a short Claude
  conversation: 8,494 of 8,555 tokens read from the cache without any reasoning, 3,499 of 8,590 when it was sent in the
  first turn and then lost (5 times the cost of that call), 9,299 of 9,360 when it was kept. Hence `roundReasoning`.

## Design

- `HttpChatModel`: a Spring AI `ChatModel` on `RestClient` and `WebClient`, given a `WireFormat` (here
  `ResponsesWireFormat`). Spring AI has one from 2.1, which needs Spring Boot 4.2. The OpenAI Java SDK was left out:
  65 MB, and it fails on fields a router leaves out.
- `OpenAiResponsesMapping.kt`: request body, stream events, reasoning. `store` is always false.
- `ToolRequestEvent.roundReasoning`: the reasoning of a model response, on its first tool call, next to `roundText`. It is
  stored in Neo4j and never serialized to clients. It is only sent back to the model that produced it.
- When a provider refuses the reasoning, the request is sent again without it. The refusals of OpenAI (encrypted
  content) and of Claude (thinking signature) are both recognised: a Requesty policy can fall back to another model
  family.
- The encrypted reasoning is asked for (`include`) when the model has a reasoning effort. Requesty returns it anyway.
- The headers configured on the provider and `X-Session-Id` (the case id) are sent. Chat completions only sends them to
  vLLM. They cannot replace the API key.

## Not done

- Reasoning of `ADVANCED` agents: they send no tool definitions, so there is none to send back.
- OpenAI's built-in tools, `previous_response_id`, and the Responses API of vLLM.
- `benchmarks/providers/agentos-model.mjs` still calls chat completions.
