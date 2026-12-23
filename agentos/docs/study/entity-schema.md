# AgentOS — Entity Schema

## Domain Entities & Relationships

> **Legend**
> - `o{`: 0..2+
> - `|{`: 1..2+
> - `||`: only 1
> - `o|`: 0..1
>
> "ADMIN or MEMBER" (and "ADMIN, MAINTAINER or MEMBER" on a `Namespace`) is an **exclusive** or: a user
> holds at most ONE of these edges per entity (the relation is a role — role changes swap the edge type,
> they never stack edges, see `PermissionRelation`). The roles form a ladder ADMIN > MAINTAINER > MEMBER,
> each superseding the weaker ones: READ traverses `[:ADMIN|MAINTAINER|MEMBER]` on a namespace
> (`[:ADMIN|MEMBER]` on a case or a user group), the `MAINTAIN` threshold `[:ADMIN|MAINTAINER]`, and
> WRITE/DELETE `[:ADMIN]`. `MAINTAINER` exists on namespaces only. The separate `[:WATCHES]` edge
> (favorites, read marks) is not a role and survives every swap.
>
> | Relation | Entities | Actions passed | Notes |
> |---|---|---|---|
> | `MEMBER` | Namespace, UserGroup, Case | `READ` | no transitive READ on owner-private Cases |
> | `MAINTAINER` | Namespace only | `READ`, `MAINTAIN` | no access to other users' Cases; not an admin for the zero-admin guard; receives deployed agents and scheduled runs like a Member |
> | `ADMIN` | Namespace, UserGroup, Case | `READ`, `MAINTAIN`, `WRITE`, `DELETE` | transitive on the namespace's Cases |

```mermaid
erDiagram
    Namespace

    User 
    User }o--o{ UserGroup : "ADMIN or MEMBER"
    User }o--o{ Namespace : "ADMIN, MAINTAINER or MEMBER"
    User }o--o{ Case : "ADMIN or MEMBER"

    UserGroup 
    UserGroup }o--|| Namespace : "BELONGS_TO"

    AiProvider 
    AiProvider }o--o| User : "BELONGS_TO"
    AiProvider }o--o| Namespace : "BELONGS_TO"

    AiModel 
    AiModel }o--|| AiProvider: "references"

    AgentConfig 
    AgentConfig }o--o| Namespace : "BELONGS_TO"
    AgentConfig }o--o| Namespace : "DEPLOYED_ON"
    AgentConfig }o--o| UserGroup : "DEPLOYED_ON"
    AgentConfig }o--o| User : "DEPLOYED_ON"
    AgentConfig }o--|| AiModel: "alias to"

    IntegrationConfig 
    IntegrationConfig }o--o| Namespace : "BELONGS_TO"
    IntegrationConfig }o--o| UserGroup : "BELONGS_TO"
    IntegrationConfig }o--o| User : "BELONGS_TO"

    Case 
    Case }o--|| Namespace : "BELONGS_TO"

    Project
    Project }o--|| Namespace : "BELONGS_TO"
    User }o--o{ Project : "ADMIN or MEMBER"
    Case }o--o| Project : "projectId (property)"

    CaseEvent 
    CaseEvent }o--|| Case : "BELONGS_TO"
```

> `AiProvider`, `AiModel`, and `IntegrationConfig` can each be scoped to a `Namespace`, a `User`,
> or both — this is the **triple-mode** `(namespaceId?, userId?)`.
>
> **Triple-mode invariant**: `(namespaceId IS NOT NULL) OR (userId IS NOT NULL)`.
> A row must always have at least one of the two set. The four legal combinations are:
>
> | `namespaceId` | `userId` | Interpretation |
> |---|---|---|
> | `N` | `null` | Namespace-shared (default, visible to all namespace members) |
> | `null` | `U` | User-global (applies for user U in every namespace) |
> | `N` | `U` | User × namespace (highest priority, only in namespace N for user U) |
> | `null` | `null` | ❌ Invalid — rejected at creation time |
>
> **User-level overlays**: when user `U` runs an agent in namespace `N`, the
> `ConfigMergeService` folds the three layers (namespace-shared → user-global →
> user×namespace) field-by-field to produce the effective runtime config. Namespace-scope list
> endpoints (`GET /api/integration-configs/by-parentId/{N}`, etc.) only return the
> `userId IS NULL` rows — user overlays are private.
>
> See [user-level-overlays.md](../user-level-overlays.md) for the full reconciliation pattern.
>
> `AgentConfig.published` gates availability: an unpublished agent cannot be assigned to any `UserGroup` and is never orchestrated.
>
> Access rule (planned): a `User` can use an `AgentConfig` only if the agent is published **and** associated to a `UserGroup` the user belongs to. Membership in a `Namespace` alone does not grant access to its agents.
>
> Open question: can a `User` be in a `UserGroup` without being a `MEMBER` of the parent `Namespace`?

---

## Runtime Concepts (non-persisted)

```mermaid
classDiagram
    class CaseRuntime {
        UUID id
        UUID namespaceId
        run()
        addUserMessage(actor, content)
        requestInterrupt()
        requestKill()
        isRunning() Boolean
    }
    class CaseEventEmitter {
        <<interface>>
        SharedFlow~CaseEvent~ events
        emit(event)
    }
    class Actor {
        String id
        String displayName
        ActorRole role
    }
    class ActorRole {
        <<enum>>
        USER
        AGENT
    }
    class MessageContent {
        <<sealed interface>>
    }
    class Text {
        String content
    }
    class Image {
        String content
        String mimeType
        int width
        int height
    }
    class CaseStatus {
        <<enum>>
        PENDING
        RUNNING
        IDLE
        KILLED
        ERROR
        isTerminal() Boolean
    }

    CaseRuntime ..|> CaseEventEmitter
    CaseRuntime --> Actor : receives messages from
    CaseRuntime --> CaseStatus : transitions through
    Actor --> ActorRole
    MessageContent <|.. Text
    MessageContent <|.. Image
```
