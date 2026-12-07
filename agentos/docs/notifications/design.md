# Multi-channel notifications: design and SDK contracts

Status: Lot 0 (design and SDK contracts) accepted; Lot 1+2 implemented (#1884): catalog-backed persisted in-app inbox, user preferences, and "added to a case" as the first producer; Lot 3 implemented (#1885): administration of channels and types by a super-admin; Lot 4 implemented (#1886): the Companion events (mentions, agent questions, confirmations, end of turn, errors) are notifications of the catalog. How to declare a type: [declaring-a-notification-type.md](declaring-a-notification-type.md). How to declare a channel and its configuration schema: [declaring-a-notification-channel.md](declaring-a-notification-channel.md). How an administrator configures them: [administering-notifications.md](administering-notifications.md). Where the implementation departs from the first proposal below, the section says so and the decision log has the reason.

## Invariants

1. Producers publish a typed notification event; they do not select a channel or inspect preferences.
2. A notification type belongs to one catalog category and declares its allowed channels.
3. Category policy supplies the default opt-in or opt-out behaviour. No notification type is mandatory in the first iterations.
4. Instance administration is the upper bound: a disabled channel or type is neither sent nor shown to users. A user can choose only among options the instance allows.
5. User preferences store explicit `(user, type, channel)` overrides only. Unchanged choices are resolved from the instance and catalog defaults.
6. Channel activation is independent of a user's type preferences. The browser pop-up of this device is not a channel: it is a presentation surface of the in-app notification, muted per device (see [Defaults](#defaults-administration-and-user-preferences)).
7. The persisted inbox is the source of truth for in-app notification history. SSE is a wake-up hint, not the delivery record.
8. A channel failure cannot block another channel or remove an inbox item.
9. Channel configuration values and secrets never appear in a catalog response or an admin read response. Secret fields are write-only.
10. Notification access is scoped to the authenticated recipient and the current permissions on any linked entity.
11. AgentOS owns the catalog and user preferences, including when a host application delegates delivery or embeds the preferences UI.

## Architecture

```text
Producer
  └─ NotificationEventPublisher.publish(type, recipient, entity, variables, language, idempotencyKey)
       └─ Catalog lookup and instance policy
            └─ User preference resolution
                 └─ Per-channel delivery records and dispatcher
                      ├─ In-app inbox (persisted)
                      │    └─ presentation surfaces of the same in-app notification, open tab only, not Web Push:
                      │       the Companion, and the browser pop-up of this device (muted per device)
                      ├─ E-mail (later, optional SMTP)
                      └─ External channel (for example Slack or a host application)
```

The catalog and channel registry are runtime extension points. Catalog descriptors are code/plugin metadata; user overrides and instance configuration are persisted. Notification payloads carry semantic variables, not rendered channel text or channel-specific fields.

## Data model and persistence (Question 1)

Use Neo4j and Spring Data Neo4j, following the flat-property node style used by `UserNode`, `CaseNode`, and other AgentOS entities. Catalog entries are contributed by loaded code and are not database nodes.

`Notification` is the canonical recipient-scoped event/outbox record. The inbox query exposes it only when an in-app delivery record exists and is accepted. If the instance disables in-app delivery, the event may remain for idempotency and other allowed channels, but it is not visible in the inbox.

| Record | Proposed node and links | Important properties and constraints |
|---|---|---|
| Inbox item | `(:Notification)-[:TO_USER]->(:User)`; optional `[:ABOUT]->(:Case)` | `id`, `recipientUserId`, `typeId`, `entityType`, `entityId`, `variablesJson`, `languageTag`, `createdAt`, `expiresAt`, nullable `readAt`, nullable `resolvedAt` (the action the notification asked for was done, see "Actionable notifications"), `idempotencyKey`. Unique idempotency key per recipient. Index `(recipientUserId, createdAt)`, `expiresAt` and `idempotencyKey`. |
| Channel delivery | `(:NotificationDelivery)-[:FOR_NOTIFICATION]->(:Notification)` | `deliveryId`, `channelId`, status, attempt count, next attempt, last safe error code, provider reference, timestamps. Unique `(notificationId, channelId)`. |
| User override | `(:NotificationPreference)-[:FOR_USER]->(:User)` | `userId`, `typeId`, `channelId`, `enabled`, `modifiedAt`. Unique `(userId, typeId, channelId)`; index `userId`. Delete the record to return to inherited defaults. |
| Instance channel setting | `(:NotificationChannelSetting)` | `id`, `channelId`, `enabled`, `configurationJson` (the whole configuration as one JSON, **encrypted** with `FieldEncryptor`, secrets included), `modifiedAt`, `modifiedBy`. Unique `id` and unique `channelId`. Sparse: no row means enabled with no configuration. |
| Instance type setting | `(:NotificationTypeSetting)` | `id`, `typeId`, `enabled`, `defaultsJson` (`{"<channelId>": true\|false}`, the instance default overrides), `modifiedAt`, `modifiedBy`. Unique `id` and unique `typeId`. Sparse: no row means enabled with the catalog defaults. |

Keep the recipient's user ID as a scalar for indexed lookup and a `TO_USER` relationship for graph consistency. Link to the case only where a notification needs navigation; inbox reads must still re-check current Case READ permission before exposing case details or a destination. Store only the fields needed to render the notification. Do not copy a full case transcript, message body, or user profile into the inbox.

Expire inbox records after 30 days, whether read or unread. A scheduled cleanup deletes expired items and their delivery records. The idempotency record must be retained at least as long as the producer retry window; otherwise a late retry could recreate an expired notification. Preferences have no time-based expiry. An unknown or unloaded catalog ID leaves an override dormant; it must not make inbox reads fail.

### Recipients without a user record (Question 7)

An invitation in V1 can notify only an existing AgentOS `User`. The guest invitation endpoint returns 422 for a person who has not signed in and therefore has no user record. Creating a pending notification addressed only by an email address is out of scope; it needs a separate invitation and consent design.

## Defaults, administration, and user preferences

Each category declares its opt-in/opt-out default for each channel it uses. A type inherits its category's channel defaults unless an instance administrator has supplied a type-level default override. User overrides are sparse: `null` means inherit; `true` or `false` is stored only after the user changes that row.

The instance setting is a hard gate, not a user preference. If the administrator disables a channel or type, it is hidden from the user's catalog and no delivery is attempted, even if a prior user override is `true`. When the instance permits it, a saved user override selects the user's choice; when none exists, use the configured instance default or the catalog category default. Retain user overrides while a channel is unavailable or disabled so that they apply if it returns.

Implemented (#1885): the precedence for a `(type, channel)` is the user's override, then the instance default an administrator set for that pair, then the catalog default (`NotificationPreferenceResolver`, pure). The gates (type enabled, channel available) are decided by `NotificationInstancePolicy`, which reads the settings again on every operation: there is no cache, so a change applies to the next publication on every instance. A registered channel is enabled unless an administrator turned it off; it can deliver only when it is enabled, its required configuration fields are present, and its own `availability(configuration)` answers `AVAILABLE`. Administration is described in [administering-notifications.md](administering-notifications.md).

Implemented (#1886): the browser pop-up of this device is **not a channel**. It is a presentation surface of the in-app notification, like the Companion: it shows the very notification of the inbox (same id, same content) and never creates a record. "Alerts on this device" is a device-local mute of pop-ups only (`localStorage`, key `agentos.notifications.enabled`): it never touches the inbox, the unread count or the Companion, and there is no per-type "this device" preference. A pop-up needs the Companion closed, the toggle on, the browser permission granted and a connected tab, and it uses the existing `window.Notification` path: it is not Web Push, and the browser and the OS own its sound (the app plays no beep). A per-device subscription for true push (service worker and VAPID) belongs to a later lot.

## SDK and plugin contracts (Question 3)

The compiled declarations are under `agentos/agentos-sdk/src/main/kotlin/io/whozoss/agentos/sdk/notification/`:

- `NotificationEventPublisher` is the producer-facing API. Its event contains a stable type ID, one recipient, optional entity reference, semantic variables, language, and an idempotency key. It has no channel ID or channel configuration.
- `NotificationCatalogProvider` contributes category and type descriptors. Categories define defaults; types define labels, descriptions, category membership, allowed channels, and optional visibility metadata.
- `NotificationChannel` is a separate PF4J extension point. It declares its descriptor and JSON Schema, reports availability, accepts a delivery request plus runtime configuration, and returns an accepted, retryable-failure, or permanent-failure result.

An extension JAR depends on `agentos-sdk`, annotates implementations with PF4J `@Extension`, and follows the existing PF4J plugin manifest and discovery setup (`agentos/docs/plugin-system.md`). A built-in channel may instead be registered by the service. The registry merges both sources at startup. Duplicate type, category, or channel IDs must fail registration with a clear diagnostic instead of silently replacing an existing descriptor.

The channel's JSON Schema supplies the admin form. A secret property is marked `writeOnly: true`; descriptors include schema and safe availability metadata, never configured values. Runtime configuration is passed only to the channel adapter. Plugins and service code must not log it. The public producer API uses only the event contract, so adding a channel does not require changing producers.

## Dispatcher semantics (Question 4)

1. A producer supplies an idempotency key stable across retries of the same source event and recipient. The publisher validates the type and recipient, then persists one notification record per recipient. Reusing the key returns the existing result. (Lot 1+2 has no outbox table: the notification record itself is the idempotency record, see the decision log.)
2. Resolve the enabled type, allowed channels, instance policy, category default and user override. The administrator's disabled state is final. A channel that is disabled or not configured is not exposed as an option and is recorded as suppressed/not-configured rather than treated as a delivery failure. (Lot 3: the order is type enabled, then channel available, then the user's effective choice; a disabled type suppresses every delivery with the reason `TYPE_DISABLED`.)
3. Create one delivery record per eligible channel. The in-app delivery is durable before an SSE invalidation is emitted; only accepted in-app deliveries appear in the inbox. A channel attempt is independently claimed and retried; the first accepted channel does not wait for another channel.
4. Persist `ACCEPTED`, `RETRYABLE_FAILURE`, or `PERMANENT_FAILURE` per channel, together with attempt count and a safe error code, plus the service's own `SUPPRESSED` status (reason `USER_DISABLED` or `CHANNEL_UNAVAILABLE`) for a channel that was not attempted. A delivery that is eligible but not yet attempted is stored as `RETRYABLE_FAILURE` with zero attempts. Use bounded exponential backoff with jitter for retryable failures and a maximum attempt/dead-letter outcome (not implemented yet: no retrying channel exists in Lot 1+2, the first one brings the worker). Do not persist raw exception messages that may contain credentials or notification content.
5. Channel ordering is not guaranteed. If a channel is turned off while an attempt is pending, mark that delivery suppressed and do not replay it automatically after re-enabling; this avoids sending old alerts unexpectedly. A temporarily unavailable but still enabled channel may retry while the notification is unexpired.
6. The inbox remains available if e-mail, browser delivery, or an external channel fails. Mark-read affects the inbox item only; it does not rewrite the outcome of other channel deliveries.

The durable notification/outbox write should share a transaction with the business event when possible. After-commit work performs channel I/O. If a producer cannot share the transaction, the caller still publishes an idempotent event and handles a retry without changing the business result.

## Multiple instances and SSE (Question 2)

`NamespaceCaseListUpdateBroadcaster` and the active case event flow are in-process `MutableSharedFlow`s with no replay. They are useful for local live UI updates, but they are neither a durable queue nor a cross-instance bus. (`CaseMentionBroadcaster`, which was one of them, is removed in Lot 4: a mention is a `case.mention` notification.)

For the first inbox release, Neo4j is authoritative. Fetch the inbox when the app opens and when SSE reconnects; an SSE frame only tells a connected client to refetch. The frame is named `notification-created` and carries only `{"id": "<notificationId>"}` on the global stream (`GET /api/cases/events/mine`). Lot 4 adds `notification-updated`, with the same `{"id"}` payload, sent when a notification of the user changed (it was resolved): the client refetches that notification with `GET /api/notifications/inbox/{id}`. Like `notification-created`, it is sent only for a notification whose in-app delivery was accepted. Add bounded periodic refresh while an inbox view is open (every 60 seconds, only while the panel is open) so a client connected to another instance still sees a newly persisted item. This gives eventual visibility without claiming instant cross-node delivery. A missed frame cannot lose the notification.

If prompt cross-instance delivery becomes a requirement, add a transactional outbox relay and a shared broker (or another explicitly chosen shared event transport). Publish only a notification ID/user ID invalidation; the recipient then fetches its authorized inbox. Use leases/claims for worker ownership and the same per-channel idempotency key to tolerate duplicate broker messages. Do not try to make a local `SharedFlow` reliable by increasing its buffer.

`ActiveCompanionSessionRegistry` is process-local, a presence count of the global-stream connections, and its `isActive()` method has no consumer today. Do not use it to skip persistence or delivery state. A later browser/push implementation may use presence as a best-effort noise reduction, while the inbox remains canonical and clients deduplicate visible events by notification ID.

## API outline (Question 10)

All user routes derive the recipient from authentication; they do not accept a caller-selected `userId`.

| Route | Purpose |
|---|---|
| `GET /api/notifications/catalog` | Visible categories/types, allowed and available channels, effective defaults and the current user's overrides. Omit admin-disabled or unconfigured channels. |
| `GET /api/notifications/preferences` | Read this user's explicit overrides. |
| `PUT /api/notifications/preferences` | Upsert or delete `(typeId, channelId)` overrides in a batch; reject unknown or disallowed catalog/channel pairs. |
| `GET /api/notifications/inbox?offset=…&limit=…` | Page the authenticated user's unexpired items, unread first and then newest first (offset pagination, `limit` clamped to 1..100, default 20). Item entity and variables are dropped when the caller can no longer read the linked entity. |
| `GET /api/notifications/inbox/unread-count` | Count unexpired items with no `readAt`. |
| `GET /api/notifications/inbox/{id}` | One item of the caller (Lot 4), with the same visibility rules as the list; not found for another user's, an unknown, an expired or an in-app-suppressed id. The items carry `resolvedAt`. |
| `PATCH /api/notifications/inbox/{id}/read` | Mark an owned item read; return not-found for another user's ID. |
| `POST /api/notifications/inbox/read-all` | Mark every unread item of the caller read; returns how many. |
| `POST /api/notifications/inbox/delete` | Delete items of the caller (#1953): `{ids: [...]}`, at most 100 (`400` above), returns `{deleted}`. An id that is not the caller's visible item is ignored. Soft delete, see the decision log. |
| `GET /api/admin/notifications/configuration` | Admin-only channel/type status and schemas, with safe secret-present flags only. |
| `PUT /api/admin/notifications/channels/{channelId}` | Admin-only enablement and configuration update. Omitted secrets preserve stored values; `clearSecrets` names the secrets to remove (same route, see the decision log). A refused configuration is a `400` `{message, fieldErrors: [{field, code, message}]}`. |
| `PUT /api/admin/notifications/types/{typeId}` | Admin-only type enablement and default overrides: `{enabled?, defaults: [{channelId, enabled?}]}`, a `null` default returning the pair to the catalog default. |

True push device registration is a later API. Do not combine it with user/type preferences.

## Secrets and channel configuration (Question 5)

Do not use `IntegrationConfig.parameters` for channel secrets: its current model documents that values are stored and returned in clear text. `AuthSetting` already demonstrates the needed boundary: `FieldEncryptor` encrypts serialized sensitive data at rest, and API mapping masks sensitive fields. Reuse that encrypted storage/masking mechanism or provide an equally strict notification-specific store; do not copy its secret values into a notification DTO.

Admin writes may submit a new secret, but reads return only `configured: true/false`. An omitted secret means preserve the current value; clearing a secret requires an explicit operation (`clearSecrets`). Do not echo secrets in validation errors, logs, schema responses, delivery results, metrics, or SSE. Channel availability can expose a non-sensitive reason code such as `NOT_CONFIGURED` or `INVALID_CONFIGURATION`.

Implemented (#1885): the configuration of a channel is stored as one JSON encrypted with `FieldEncryptor` (the pattern of `AuthSetting`), secrets included; they are separated only at the API boundary, by the `writeOnly` keyword of the channel's schema. `NotificationSecretExposureSpec` guards that no secret is in any admin or user response, nor in any log line.

## Case sharing and event hook (Question 6)

`PermissionService.applyShareBatch` delegates to the permission repository, clears its cache and returns the affected user IDs. It publishes no domain event. Both `CaseMembershipController` guest/member sharing and `CaseSharingService` need an explicit notification producer call at the case-sharing boundary, using only users whose permission grant actually applied. Keep this behavior out of the generic permission service, which does not know that a case share is an invitation.

Emit after the permission change commits, or record an outbox event in the same transaction. A failed notification must not falsely announce a failed permission grant; the durable outbox makes the alert retryable. (Lot 1+2 emits after the grant, best-effort, with no outbox: a failed publication is logged, with ids only, and lost.) Do not use the namespace case-list signal as the invitation event: sharing does not publish it, and its global SSE handler checks namespace READ permission. A guest has case access without namespace access, so that signal would not reach them even if emitted.

The existing guest endpoint requires an already-known user and grants only case MEMBER. Therefore V1 can address that user by AgentOS ID. Unknown email addresses remain outside the notification model until a separate pending-invitation flow exists.

## Host channel and delegated mode (Question 9)

The stable outbound contract is the same semantic envelope used by a local channel: `typeId`, authenticated AgentOS recipient ID, optional entity type/ID, variables, locale, notification ID and idempotency key. The host adapter maps the recipient to a host user within an explicit tenant/workspace mapping. Never derive identity from an email address: the current `User.email` may be derived from `externalId` and is not verified.

In delegated mode, an administrator disables selected local delivery channels and enables the host channel. AgentOS still resolves catalog visibility and preferences before handing an eligible event to the host channel. The host may embed the catalog/preferences APIs, but it does not become a second preference store. The host channel must report acceptance/failure through the same channel delivery contract. A tenant mismatch, missing identity mapping, or revoked host identity is a non-delivery result, not a fallback to another user's identity.

This contract is independent of any one host product. Slack can be a later channel example; it is not a design dependency.

## Existing flow migration (Question 8)

Implemented (#1886), see "Final catalog (Lot 4)" below for the types, the recipients and the keys.

Keep case events as the conversation/runtime history. The catalog migration adds a notification projection for the events that warrant attention away from the active view; it does not replace event persistence or live UI updates.

| Existing event/signal | Notification treatment |
|---|---|
| Case shared/invited | The `case.added` type (the name of #1884, not `case.shared`), implemented in Lot 1+2. Direct recipient is the newly granted case member; do not notify every existing member, nor a user who already held a relation (a role change is not an addition), nor the initiator. E-mail is opt-out/default-on for this type when the channel is configured, as already decided; it is declared but no e-mail channel is registered yet, so it is hidden. |
| `case-mention` | The `case.mention` type, implemented in Lot 4 (the `case-mention` frame and `CaseMentionBroadcaster` are removed). Recipient: each mentioned member of the case. The message snippet stays only as bounded semantic context (200 characters). |
| `QuestionEvent` | Notify the run initiator that an answer is needed; it remains a live case event too. |
| `PendingConfirmationEvent` | Notify the run initiator that an explicit confirmation is needed. |
| `AgentFinishedEvent` | Notify the initiating user that their run ended. Do not fan out to all case readers by default. |
| `ErrorEvent` | Notify the initiating user of a failed run, with a safe summary and case link. Do not include raw exception data. |
| `AnswerEvent`, `ConfirmationResolvedEvent` | Keep as live UI/history signals that resolve an actionable question/confirmation. They normally update or close the relevant UI state; do not create another inbox item. |
| `AgentRunningEvent`, status changes, tool/thinking/text-chunk events, `CaseUpdatedEvent`, sub-case lifecycle, list invalidation and presence | Keep as runtime/UI refresh signals. They are high-volume or state synchronization, not separate user notifications. |

The exact recipient for agent events is the user whose action launched the run, not the last editor or every case member. If a future event lacks a reliable initiating user, leave it as a UI event until that identity is available. A future notification can link to its source `CaseEvent` ID for traceability without copying the event body.

The current `NOTIFIABLE_EVENT_TYPES` set is an SSE filter, not a product notification catalog. During Lot 4, retain `QUESTION`, `PENDING_CONFIRMATION`, `AGENT_FINISHED`, and `ERROR` as notification sources; treat `ANSWER` and `CONFIRMATION_RESOLVED` as reconciliation/closure signals. Do not create catalog entries for every value in `CaseEventType`.

## Documentation debt (Question 11)

`agentos/docs/collaborative-case-chat.md` said that HUMAN messages have ordinary-text-only mentions. `CaseServiceImpl.addMessage` calls `CaseMentionService.notifyMentions` in both explicit HUMAN mode and AGENT mode (excluding the addressed agent name). The sentence was corrected in Lot 1+2, and again in Lot 4: a HUMAN message still does not start an agent turn, but a recognized person mention is a `case.mention` notification of the mentioned member's inbox, shown by the Companion when it is open. The debt is resolved.

## Final catalog (Lot 4)

The types the service itself contributes. Every one of them is in-app only: the Companion and the browser pop-up are presentation surfaces of the in-app notification, not channels.

| Category (default) | Type | Title | Recipient | Idempotency key | Notes |
|---|---|---|---|---|---|
| `shared-cases` (in-app opt-out, e-mail opt-out) | `case.added` | Added to a case | the user newly added | per operation | Lot 1+2, unchanged. In-app and e-mail (declared, not registered). |
| `shared-cases` | `case.mention` | Mentioned in a case | the member named with `@handle` | `case.mention:{caseId}:{userId}:{operationId}` | In-app only. A message that names someone is a mention: there is no distinct "shared-case message" type, no existing flow produces one. |
| `my-agents` (in-app opt-out) | `agent.question` | An agent asks you a question | the run owner, or the person a question is addressed to | `agent.question:{questionEventId}` | Not for an OAuth authorization question (its text is an authorization URL with a `state`). |
| `my-agents` | `agent.confirmation_required` | An agent needs your confirmation | the run owner | `agent.confirmation_required:{pendingEventId}` | |
| `my-agents` | `agent.finished` | Agent finished | the run owner | `agent.finished:{caseId}:{turn anchor}` | Not for a sub-case. One per user turn. |
| `my-agents` | `agent.error` | Agent error | the run owner | `agent.error:{caseId}:{turn anchor}` | Not for a sub-case. No error text: only ids, the case title and the agent name. |

The run owner is the user of the last `MessageEvent` that started an agent turn in the effective conversation, the identity the runtime runs the agent with; members who did not start a run are not alerted for it. The turn anchor is the id of that message, or of the last answer: a redirect chain, a resumption, the synthetic end of a stopped turn and repeated errors of one turn collapse into one notification (#392). A question or a confirmation of a sub-case is notified with the root case in its variables, so that the Companion groups it there.

Variables: `caseId`, `namespaceId`, `caseTitle`, `rootCaseId`, `rootCaseTitle`, `initiatorName` on every type; `sourceEventId`, `agentName`, `question` (500 characters), `options` (20 of 200), `questionType` for a question; `sourceEventId`, `toolName`, `inputPreview` (160) for a confirmation; `agentName` for the end and the error; `byUserId`, `byName`, `snippet` (200) for a mention.

The producers are `CaseMentionService` and `CaseEventNotifier`, fed by `CaseServiceImpl.storeEvent`, the single persistence path of every case event. They only publish an event, or ask the resolver to close a key: `NotificationProducerBoundarySpec` fails when they name a channel, a broadcaster, the recorder, a repository or the dispatcher.

### Actionable notifications

A question and a confirmation ask for an action. When it is done (an `AnswerEvent`, a `ConfirmationResolvedEvent`), the notification of the same id is **resolved**: `resolvedAt` is set (and `readAt`, if it was not), the item keeps its place and its label, and the bell shows it as resolved. The service-side `NotificationResolver.resolve(idempotencyKey)` does it (it is not in the SDK: no plugin needs it yet), and a `notification-updated` frame tells the recipient's tabs. An answer of someone else to a question addressed to a user does not resolve it. Dismissing a Companion card resolves nothing and changes nothing in the inbox.

## Events that remain UI signals

These are not notifications and are not part of the catalog:

- `namespace-case-list-updated` (the case list went stale), and the per-case `case-event`, `case-presence` and `case-hand-raises` frames (the raised hands of the agents invited into a room, #1938: a pure UI signal of the per-case stream);
- the raw notifiable case events still sent on the global stream (`QuestionEvent`, `PendingConfirmationEvent`, `AgentFinishedEvent`, `ErrorEvent`, `AnswerEvent`, `ConfirmationResolvedEvent`): live UI only, the Companion no longer reads them;
- `AgentRunningEvent`, status changes, tool, thinking and text-chunk events, `CaseUpdatedEvent` and the sub-case lifecycle.

## Lot boundaries and exit conditions

The design keeps the planned sequence:

0. This document, SDK contracts and producer/channel boundary test; no channel implementation.
1+2. Catalog-backed persisted in-app inbox/preferences, with case sharing as the first producer. **Implemented (#1884).**
3. Instance admin controls for channels/types and secret-safe configuration. **Implemented (#1885).**
4. Migrate mentions and selected actionable agent events; leave UI synchronization events alone. **Implemented (#1886).**
Later. Optional SMTP, real Web Push, host channel and other channels. E-mail for `case.added` defaults on for the user only when configured and permitted by the instance.

Before each later lot: verify the previous implementation against this document, update this document and its decision log for any accepted deviation, and pass the repository's tests/CI. A run must receive this file as required context; an issue link alone is not enough for a factory run.

## Risks and human arbitration

- **Cross-instance latency:** V1 polling gives eventual, not immediate, arrival when the SSE connection lands on another process. Choose a shared broker/outbox transport before promising real-time multi-node delivery.
- **Initiator identity:** event migrations must carry a stable run owner; deriving one from the last conversation message can notify the wrong collaborator.
- **Secret boundary:** current `IntegrationConfig` is unsuitable for credentials. The admin API and the channel runtime path must be reviewed before adding SMTP or external integrations.
- **Dynamic catalog changes:** plugin removal, identifier renames and stale user overrides need an explicit compatibility policy. Keep IDs stable; dormant overrides are harmless but should be observable to admins.
- **Permission changes after delivery:** inbox records can outlive case membership. Re-check permissions on read and avoid returning restricted case titles/snippets.
- **Retention and privacy:** 30-day inbox retention and minimal semantic variables are defaults; legal/product owners should confirm any longer retention or storing message snippets.
- **External delivery:** tenant/user mapping, data minimization, rate limits and retry idempotency need review before enabling a host or Slack channel.
- **No mandatory type:** this is an agreed first-iteration policy. If security or account lifecycle events later require non-disableable delivery, record that as a new product decision rather than silently bypassing preferences.

Human review is required for the V1 polling interval and whether the 30-day retention includes read items. The design otherwise preserves the decisions already made: category opt-in/opt-out, no mandatory type, instance administration above catalog defaults and user choices, sparse user overrides, AgentOS preference ownership, current browser notifications before real Web Push, and progressive lots.

## Decision log

| Date | Decision | Reason | Origin |
|---|---|---|---|
| 2026-12-01 | Categories provide opt-in/opt-out defaults; no mandatory notification type in the first iterations. | Defaults stay understandable while users can disable every type. | #1883 and product pre-cadrage |
| 2026-12-01 | Instance administration gates channels/types; catalog/category supplies inherited defaults; user preferences store explicit overrides only. | Admin controls what may be sent; adding catalog types requires no preference migration. | #1883 and product pre-cadrage |
| 2026-12-01 | AgentOS remains source of truth for catalog and preferences in delegated mode. | Avoid split-brain settings when the same user appears in a host application. | Product decision in pre-cadrage |
| 2026-12-01 | Browser notifications remain an open-tab feature in the early lots; true push is later. | Reuse current browser path without claiming service-worker delivery. | Product pre-cadrage; #1886 |
| 2026-12-01 | Case-share notification is emitted explicitly for each newly granted recipient after commit. | The permission service emits no domain event; namespace list updates do not reach guests. | Code inspection for #1883 |
| 2026-12-01 | Persisted inbox plus reconnect fetch and bounded polling is the V1 cross-instance fallback; shared broker remains a later requirement for low-latency fan-out. | Local flows are process-bound; persistence prevents lost notifications. | Answer to Question 2 in #1883 |
| 2026-12-01 | Invite notification is limited to an existing AgentOS user. | The guest invite endpoint does not create users and currently returns 422 for an unknown identity. | Answer to Question 7 in #1883 |
| 2026-12-01 | Notifications are a projection of selected actionable events; UI refresh and event-history signals remain unchanged. | Avoid inbox noise and preserve the case event stream's existing responsibilities. | Answer to Question 8 in #1883 |
| 2026-12-01 | The first notification type is `case.added`, not `case.shared`. | The name of issue #1884 and of the user's mental model ("added to a case"); ids are stable, so it is fixed before any data exists. | #1884 |
| 2026-12-01 | A route `POST /api/notifications/inbox/read-all` marks the whole inbox read. | Required by #1884; the design had listed it as a future route. | #1884 |
| 2026-12-01 | The inbox is ordered unread first, then newest first, with offset pagination (`offset`, `limit` of at most 100) instead of a cursor. | An unread-first order makes a stable cursor costly; volumes are bounded by the 30-day retention. | #1884 |
| 2026-12-01 | Delivery records carry a service-side `SUPPRESSED` status (reason `USER_DISABLED` or `CHANNEL_UNAVAILABLE`) besides the three SDK results. The notification record is kept for idempotency even when in-app is suppressed. | A channel that was not attempted is neither a failure nor an acceptance, and the design already allowed keeping the record. | #1884 |
| 2026-12-01 | No transactional outbox in Lot 1+2: the producer publishes after `applyShareBatch` returned, a failed publication is logged and lost, and the grant is never affected. The idempotency key carries a per-operation id, so the idempotency record lives as long as the inbox retention. | The permission service shares no transaction with Neo4j notification writes, and the only channel (in-app) is the persisted record itself. An outbox is a later lot, with the first channel that retries. | #1884 |
| 2026-12-01 | The SSE hint is the `notification-created` frame with payload `{id}` on the global stream; the client refetches on it, on (re)connection, and every 60 s while the inbox panel is open. | A hint carries no content, so the inbox stays the record and nothing can leak through the stream. Bounded polling covers a client connected to another instance. | #1884 |
| 2026-12-01 | The built-in channel id is `in-app`. `email` is declared by `case.added` (default on) but not registered, hence hidden until the e-mail lot. | A channel that is not registered or not available is invisible, so the screen and the delivery follow what the instance can actually do. | #1884 |
| 2026-12-01 | Catalog visibility evaluates only `requiredRole = "SUPER_ADMIN"`; any other role hides the type. `requiredEntityPermission` applies at delivery time only and no type uses it yet. | Fail closed: a condition the service cannot evaluate must not expose a type. An entity permission has no entity in a catalog view. | #1884 |
| 2026-12-01 | An inbox read drops the `entity` and the `variables` of an item whose case the user can no longer read, and the item keeps its place and its label. | The case title and the name of who added the user are restricted data once access is gone, while the entry itself is the user's own history. | #1884 |
| 2026-12-01 | Lot 1+2 is implemented. | Catalog and channel registries, inbox, preferences, the `case.added` producer on the three sharing paths, the bell and the preferences screen. Instance administration (lot 3) and the migration of mentions and agent events (lot 4) are not. | #1884 |
| 2026-12-01 | The configuration of a channel is stored as one encrypted JSON (`configurationJson`, `FieldEncryptor`, the whole value as one unit, like `AuthSetting`), not as non-secret settings plus secret references. Secrets are separated only at the API boundary, by the `writeOnly` keyword of the schema. | One encryption path already proven for `AuthSetting`; no second store to keep consistent, and no secret ever in a node property in clear. | #1885 |
| 2026-12-01 | A registered channel is enabled by default (no row means enabled). It can still not deliver until its required fields are present and its own `availability` answers `AVAILABLE`, so an unconfigured plugin channel stays invisible. | A fresh instance behaves as before (in-app on), with no row to write and no migration. | #1885 |
| 2026-12-01 | A type an administrator disabled is still recorded, for idempotency and the receipt contract of producers, with every delivery `SUPPRESSED` and the new reason `TYPE_DISABLED`: no inbox entry, no signal, and nothing is replayed when the type is enabled again. | A producer must not be able to tell whether a type is on, and a replay of old alerts after re-enabling would be a surprise. | #1885 |
| 2026-12-01 | The configuration schema of a channel is a documented subset of JSON Schema (flat object, scalar properties, a listed set of keywords, `writeOnly` for secrets), checked at startup (a failure names the channel and the property) and validated by the service, with no external validator. | No message can echo a submitted value, because every message is built from the schema only. | #1885 |
| 2026-12-01 | A missing required field is not a save error: the channel is `NOT_CONFIGURED`. | An administrator can save step by step, or clear a secret, without the screen refusing a half-filled form. | #1885 |
| 2026-12-01 | A secret is cleared with the `clearSecrets` list of the same `PUT`, not with a distinct operation. | The design asked for an explicit operation: this is as explicit, with one route less. | #1885 |
| 2026-12-01 | No "test channel" action in Lot 3, and no SDK change. | No registered channel can support it (in-app needs no configuration) and it needs an SDK contract; it comes with the first external channel. | #1885 |
| 2026-12-01 | A user preference on a type an administrator disabled, or on a channel that is not available, is refused with a `400` and nothing is written. The choices already stored are kept and apply again on re-enabling. | A user can choose only among options the instance allows (invariant 4), and an override is never lost. | #1885 |
| 2026-12-01 | The settings are read from Neo4j on every publication and every catalog read, with no cache. | A change applies at once, on every instance, at the price of two small reads per operation. | #1885 |
| 2026-12-01 | An instance default may only target a channel that is registered and allowed by the type; anything else is a `400`. | A default for a pair that can never deliver would be a silent no-op. | #1885 |
| 2026-12-01 | Lot 3 is implemented. | Sparse encrypted instance settings, the instance policy gating the recorder, the dispatcher and the user catalog, the three super-admin routes, the administration screen. Lot 4 (mentions and agent events) is not. | #1885 |
| 2026-12-02 | In-app is the only catalog channel of the migrated types. The Companion and the browser pop-up are presentation surfaces of the same in-app notification: no device channel, no per-type device preference, no second delivery record. | One notification, one id: the bell, the Companion and the pop-up cannot disagree, and the in-app preference of a type governs all three. | #1886 |
| 2026-12-02 | "Alerts on this device" is a device-local mute of browser pop-ups (the `localStorage` key `agentos.notifications.enabled` is kept); it never affects the inbox, the unread count or the Companion. A pop-up needs the Companion closed, the toggle on, the permission granted and a connected tab. Not Web Push. | The user keeps the setting they had, and a device choice does not belong on the server. | #1886 |
| 2026-12-02 | Catalog: category `my-agents` (in-app opt-out) with `agent.question`, `agent.confirmation_required`, `agent.finished`, `agent.error`; `case.mention` in `shared-cases`. No distinct "shared-case message" type. | No existing flow produces a shared-case message, and a message that names someone is a mention. | #1886 |
| 2026-12-02 | Agent events are projected from `CaseServiceImpl.storeEvent`, the single persistence path, by `CaseEventNotifier`. The recipient is the run owner, or `QuestionEvent.userId`. Members who did not start a run are no longer alerted for it. | Deliberate change from the fan-out of the raw stream: an alert is for the person who can act on it (design, Existing flow migration). | #1886 |
| 2026-12-02 | Bursts collapse by idempotency key: finished and error once per user turn (the id of the opening message or answer), question and confirmation once per source event. | #392 and #378: too many completion notifications. | #1886 |
| 2026-12-02 | A question or a confirmation of a sub-case is notified with the root case in the variables; the end and the error of a sub-case are not notified. | Same grouping rule as the Companion had. | #1886 |
| 2026-12-02 | An OAuth authorization question is not notified, and `agent.error` carries no error text. | The text of an authorization question is a URL with a `state`, which must not stay 30 days in an inbox; an error text can quote a secret. | #1886 |
| 2026-12-02 | Resolution: an answer or a resolved confirmation sets `resolvedAt` (and `readAt`) on the same notification, through the service-side `NotificationResolver.resolve(idempotencyKey)` (not in the SDK), and sends `notification-updated {id}`. Dismissing a Companion card resolves nothing. | The inbox keeps the history, and what was acted on says so. No plugin needs the resolver yet. | #1886 |
| 2026-12-02 | The Companion is driven by `notification-created`, `notification-updated` and `GET /api/notifications/inbox/{id}`, keyed by the notification id; it no longer reads raw case events. The raw frames stay on the global stream for now. | One source for the bell and the Companion. Removing the raw frames is a follow-up once nothing reads them. | #1886 |
| 2026-12-02 | The `case-mention` frame and `CaseMentionBroadcaster` are removed. The question text, the options and the mention snippet are bounded variables (500, 20 of 200, 200 characters). | A mention is a notification now; unbounded text would be stored 30 days. | #1886 |
| 2026-12-02 | Known limit: the "Companion open" check is per tab. Two tabs of one browser, one with the Companion open, may still show a pop-up from the other; the OS collapses copies by the tag, which is the notification id. A cross-tab Companion presence is a follow-up. | Bounded by the tag, and rare. | #1886 |
| 2026-12-02 | Lot 4 is implemented. | Catalog, resolver, `CaseEventNotifier`, `case.mention`, `GET /api/notifications/inbox/{id}`, `notification-updated`, the Companion and the device toggle on notifications. | #1886 |
| 2026-12-02 | The `notification-updated` frame is documented here and in the KDoc of `GlobalCaseEventSseController`, not in the OpenAPI description of `GET /api/cases/events/mine`. That description is generated into the committed spec and is left unchanged in this lot. | The spec is maintained by hand while the generator cannot be run by the delivery agent: a rewrapped description cannot be produced reliably. Updating it is a follow-up for the next regeneration. | #1886 |
| 2026-12-02 | The raised hands of the agent room (#1938, `case-hand-raises`) stay a UI signal of the per-case stream. They are not a notification type in this lot. | An "agent raised its hand" notification is a new type, and needs its own ticket. | #1886 |
| 2026-12-03 | Deleting from the inbox is a soft delete: `deletedAt` is set, the record is purged at expiry by the existing cleanup, and the idempotency key still finds it. One route, `POST /api/notifications/inbox/delete` (at most 100 ids), and each deleted id is signalled `notification-updated`. | A late duplicate of the same event (a retried producer, a second `agent.finished` of the turn) must not recreate what the user just deleted. One nullable property, no migration. | #1953 |
| 2026-12-03 | The inbox groups by root case on the client, from `variables.rootCaseId` (fallback: the Case entity of the item); there is no server-side grouping and no extra call. | The items already carry `rootCaseId` and `rootCaseTitle`; the grouping key is the Companion's. | #1953 |
| 2026-12-03 | The admin default of a type per channel is an explicit On/Off switch showing the effective default; the screen no longer offers "inherit". The API still accepts `null`. | One plain control; the effective default is already computed, so there is no migration. | #1953 |
| 2026-12-03 | The in-app channel is titled "In-app"; the channel statuses stay internal (no badge), and a channel that cannot deliver still shows its consequence sentence. | The status vocabulary meant nothing to an administrator; revisit with a second channel. | #1953 |
| 2026-12-08 | The wording of a notification is a client-side presentation shared by the bell, the Companion and the browser pop-up (`presentNotification`, `libs/agentos-ui/src/lib/utils/notification-content.ts`); the server `title` (the type label of the catalog) is the fallback for a type the client does not know. | One wording, three surfaces that cannot disagree; the bell names the agent ("Archay finished") instead of the catalog label ("Agent finished"). | #2039 |
