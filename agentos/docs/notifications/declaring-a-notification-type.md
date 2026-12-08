# Declaring a notification type

A notification type is a line of the catalog: a stable id, a label, the channels it may use. Declaring one is all it takes for users to
see it in their preferences with its default, and for a producer to publish it. No user interface, no migration, no preference row.

The design and its invariants are in [design.md](design.md); this page is the how-to.

## 1. Declare it in a catalog provider

Depend on `agentos-sdk` and implement `NotificationCatalogProvider`. In the service, make it a Spring `@Component`; in a plugin, annotate
it with PF4J `@Extension` (see [the plugin system](../plugin-system.md)). The registry merges both sources at startup.

```kotlin
@Component
class ReportsCatalogProvider : NotificationCatalogProvider {
    override fun categories() =
        listOf(
            NotificationCategoryDescriptor(
                id = NotificationCategoryId("reports"),
                title = "Reports",
                description = "Reports generated for you.",
                defaultPolicyByChannel = mapOf(NotificationChannelId("in-app") to NotificationDefaultPolicy.OPT_IN),
                subgroup = "Finance", // optional
            ),
        )

    override fun types() =
        listOf(
            NotificationTypeDescriptor(
                id = NotificationTypeId("report.ready"),
                categoryId = NotificationCategoryId("reports"),
                title = "Report ready",
                description = "A report you asked for is ready.",
                allowedChannels = setOf(NotificationChannelId("in-app")),
            ),
        )
}
```

- **Ids are stable.** Never rename one: a user's choice is stored against the id and would silently stop applying. A type that is removed
  leaves its choices dormant, which is harmless; an unknown type never breaks the inbox.
- **The category carries the default**, per channel: `OPT_OUT` is received until the user turns it off, `OPT_IN` is off until the user
  turns it on. The screen says so in words ("You receive these by default", "Turn on only what you need"). No type is mandatory.
- **`allowedChannels`** lists what the type may use. A channel that is not registered or not available is invisible: it has no column and
  is never attempted. `email` is declared by `case.added` but nothing registers it yet, so users do not see it.
- **`visibility`** (optional) hides the type from the catalog view. Only `requiredRole = "SUPER_ADMIN"` is evaluated; any other role hides
  the type. `requiredEntityPermission` cannot be evaluated without an entity: it applies at delivery time only.
- A **duplicate** category or type id, or a type of an unknown category, stops the startup with a message naming the id and both providers.
- **An administrator may turn the type off, or override its default per channel**, for the whole instance (see
  [administering-notifications.md](administering-notifications.md)). Those settings are stored against the type id too, so the id must stay
  stable for them as well. You write nothing for it: a disabled type is simply not sent and not shown to users.

## 2. Publish it

A producer depends on `NotificationEventPublisher` and nothing else of the subsystem. It gives a type, **one** recipient, an entity and
semantic variables; it never names a channel and never reads a preference.

```kotlin
publisher.publish(
    NotificationEvent(
        typeId = NotificationTypeId("report.ready"),
        recipientUserId = userId,
        entity = NotificationEntityReference("Case", caseId),
        variables = objectMapper.createObjectNode().put("reportName", name),
        occurredAt = Instant.now(),
        idempotencyKey = "report.ready:$reportId:$userId",
    ),
)
```

- **Idempotency key.** Stable across retries of the same source event for the same recipient, and different for a new occurrence. It must
  not contain a secret or user-facing text. Publishing a key already recorded returns the original notification and does nothing else.
  `case.added` includes a per-operation id, so that a user added, removed and added again is told twice.
- **Variables are semantic**: ids, names, roles. Never rendered text, never a message body, never anything specific to one channel.
  They are read by the inbox to render the entry and, for a case, are dropped when the recipient can no longer read it.
- **Failure.** `publish` throws on an unknown type or recipient. A producer that has already done something irreversible (a permission
  grant) catches it and logs ids only, as `CaseAddedNotifier` does: an alert must never turn a success into a failure.
- Producers of `caseFlow`, `caseEvent` and `casePlugin` must not import `io.whozoss.agentos.sdk.notification.channel`, and may import
  from `io.whozoss.agentos.notification` only `NotificationIds` and `NotificationResolver`: not a broadcaster, the recorder, a repository
  or the dispatcher (`NotificationProducerBoundarySpec` guards it).

### Actionable types

A type that asks for an action (a question to answer, an action to approve) can be closed once the action is done. Keep the idempotency
key **derivable from the source event** (`agent.question:{questionEventId}`), and call the service-side `NotificationResolver`:

```kotlin
resolver.resolve("agent.question:$questionId")
```

It sets `resolvedAt` (and `readAt`, if it was not) on the notification recorded under that key, keeps its id and its place in the inbox,
and sends a `notification-updated` hint with the id to the recipient's stream when the recipient can see it, so that a client refetches
it (`GET /api/notifications/inbox/{id}`). It returns how many notifications it resolved. The resolver is **not part of the SDK**: no
plugin needs it yet. A producer under `caseFlow`, `caseEvent` or `casePlugin` may use it, and nothing else of the subsystem.

## 3. What the user gets, with no further work

- A row in the notification preferences of the user settings (`/user`), built from `GET /api/notifications/catalog`: category, optional subgroup, the type
  label and description, one switch per available channel. Nothing in the client names a type.
- Delivery to the persisted inbox when the in-app channel is on for them, a `notification-created` hint on their stream, and the unread
  count of the bell. When the in-app delivery is accepted, the Companion and the browser pop-up of the user's device show it too: they
  are presentation surfaces of the same notification, not channels, so a type needs nothing for them. A new type is shown in the bell
  with its catalog `title` until the client gives it a wording in `notification-content.ts` (`presentNotification`, shared by the bell,
  the Companion and the pop-up); the Companion shows a card only for the kinds of `companion-notification-mapper.ts`.
- An expiry of 30 days, read or not, and the cleanup that goes with it.

## 4. What is stored

Only what a user explicitly chose: one `NotificationPreference` row per `(user, type, channel)` they changed. Reading the catalog,
publishing, or returning a choice to its default stores nothing, and a new type needs no migration. `NotificationPreferenceSparsenessSpec`
guards it.
