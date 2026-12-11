# Projects

A **project** is a siloed sub-space of a namespace: its own cases, its own files (and with them its memory) and its own
case history, while it keeps using the agents, the integrations and the files of the namespace. It is a flat level
below the namespace: projects do not nest.

> **Naming.** This has nothing to do with the Coday *project* (the local directory a Coday session works in, the
> worktrees of #572 and #573). In the API (`/api/projects`), the SDK and the UI, "project" always means this entity.

## Model

```
(Project {id, namespaceId, name, nameKey, description, visibility, removed})-[:BELONGS_TO]->(Namespace)
(User)-[:ADMIN|MEMBER]->(Project)
(Case {..., projectId: String?})-[:BELONGS_TO]->(Namespace)
```

- `Case.projectId` is a **property**, not an edge: moving a case is one property write per case of its tree. `null` is a
  namespace-level case, which every case created before projects is: there is no migration. Indexes: `case_project_id`,
  `project_namespace_id`.
- `EntityType.PROJECT` is **owner-private** and a namespace child. A namespace ADMIN is ADMIN of every project of the
  namespace, with no edge on the project. A namespace MEMBER gets **no** transitive READ: they list the projects (names,
  never content) and read only those they belong to.
- A project name is required, trimmed, 1 to 100 characters, and unique in the namespace ignoring case (`nameKey`). A race
  creating two equal names is accepted: nothing but the name is shared.
- `visibility` is `PUBLIC` (default) or `PRIVATE`: it decides who sees that the project **exists**, never who reads its
  content. The stored property is nullable: **null means `PUBLIC`**, so the projects created before it need no migration
  (a stored value this version does not know reads as `PRIVATE`, fail closed). The rule is
  `ProjectAccessPolicy.canSeeExistence`.
- Deleting or archiving a project is **not** supported yet.

## Who can do what

| | namespace admin | project admin | project member | project guest | namespace member, not in the project |
|---|---|---|---|---|---|
| see that a **public** project exists (name, description) | yes | yes | yes | only the projects they are in | yes |
| see that a **private** project exists | yes | yes | yes | only the projects they are in | no: not listed, not named anywhere |
| read the cases of the project | yes | yes | yes | yes | no (404) |
| write a case of the project (address an agent, rename, delete, share) | yes | yes | only a case they are direct ADMIN of | no | no |
| create a case in the project | yes | yes | yes | no | no |
| read the project files | yes | yes | yes | yes | no (404) |
| write the project files, the memory included | yes | yes | yes | no (403) | no |
| read the namespace files, cases and memory | yes | yes | yes | no | yes |
| use the agents and the integrations of the namespace | yes | yes | yes | no agent ever answers them | yes |
| edit the project, manage its members, invite a guest | yes | yes | no | no | no |
| move cases and files | yes | only files between two projects they both administer | no | no | no |

A **guest** is computed, never stored: a project member who holds no relation on the namespace and is not a
super-admin (`findGuests`). A guest is always MEMBER, never ADMIN (422). A guest has exactly the rights of a case guest
(see [collaborative-case-chat.md](collaborative-case-chat.md#guests)), on every case of the project: they read it and
post `HUMAN` messages, and never hold Case WRITE, so they never start an agent turn, answer an agent question, ask a
side question or upload.

`ProjectAccessPolicy` is the one place that answers "may this user read, contribute to, or administer this project, and
are they a guest of it".

## The permission rule of a project case

For a case with no project nothing changes. For a case with a `projectId`, in `Neo4jPermissionRepository`:

- READ: a direct case edge **and** a relation on the project; or a relation on the project; or a namespace ADMIN.
- WRITE: a project ADMIN, a namespace ADMIN, or a direct case ADMIN who still holds a relation on the project.

A direct relation on a project case therefore grants nothing to a user removed from the project: removing someone from a
project removes their access to all its cases at once. `ShareCase` and `PATCH /api/cases/{id}/members` refuse users with
no relation on the project (`NOT_IN_PROJECT`, 422), and `POST /api/cases/{id}/guests` is refused on a project case
(invite the guest on the project).

The permission cache is cleared by every membership change and by a case move (`PermissionService.invalidateAll`).

## API

| Route | Gate | |
|---|---|---|
| `GET /api/projects?namespaceId=` | Namespace READ | the public projects of the namespace, and the private ones the caller can see (member, namespace admin, super-admin), with the caller's role, `accessible` and `visibility` |
| `GET /api/projects/mine` | authenticated | the projects the caller holds a direct relation on, any namespace: a guest's entry point |
| `GET /api/projects/{id}` | Project READ (404 otherwise) | the project with the caller's role and rights |
| `POST /api/projects` | Namespace READ | creates it, the creator becomes ADMIN; optional `visibility` (`PUBLIC` when absent); 409 when the name is not available (generic message, see Known limits) |
| `PUT /api/projects/{id}` | Project WRITE | name, description and `visibility` (null keeps the current one) |
| `GET` / `PATCH /api/projects/{id}/members` | Project READ / WRITE | a new member must hold a relation on the namespace (422, pointing to the guest invitation) |
| `POST /api/projects/{id}/guests` | Project WRITE | a guest, with the risk acknowledged (400 otherwise) |
| `GET /api/projects/{id}/guest-candidates?query=` | Project WRITE | bounded like the case one |
| `GET /api/cases/by-project/{projectId}` | Project READ | every case of the project, sub-cases included |
| `POST /api/cases/{caseId}/move/preview`, `POST /api/cases/{caseId}/move` | Case READ, then Namespace WRITE | see below |
| `POST /api/exchange/file-moves/preview`, `POST /api/exchange/file-moves` | authenticated, rights in the service | see below |

The namespace-level case lists (`/by-parentId/{ns}`, `/by-parentId/{ns}/mine`, `/by-user/in-namespace`) exclude project
cases. A case created from a project case (a sub-case, or one started by `FreeCaseStarter`) belongs to the same project;
`FreeCaseStarterForUser` refuses a target user who cannot contribute to it.

## Resources: shared and local

- **Shared with the namespace**: the agents and the integrations stay managed at namespace level. A project case keeps its
  `namespaceId`, so agent resolution is unchanged.
- **Local to the project**: its files (the third exchange scope, `PROJECT`, rooted at
  `<mountRoot>/<namespaceId>/projects/<projectId>/shared`), its memory, and its case history.

### Memory

There is no memory entity. The memory is a file convention: **`MEMORY.md` at the root of the files** of the scope. The
project memory is `MEMORY.md` of the `project-exchange` scope, the namespace memory is `MEMORY.md` of the
`namespace-exchange` scope. When the project scope is granted, the `## File scopes` block of the agent's instructions
says so, and tells the agent to read them at the start of a task and to update the project memory when the user asks it
to remember something about the project (the namespace memory only when asked).

### Case history

`ListCases` and `SearchCases` run from a project case cover the namespace-level cases of the user **and** every case of
the current project (provided the user reads it). Run from a namespace-level case they cover the namespace-level cases
only. They never cover another project's cases. `ReadCase` and `agentos://case/<uuid>` links still work across
projects, but only on a case the user can already read.

## Moving

A namespace admin moves a **root** case between the namespace level and the projects of its namespace, with its
sub-cases (every descendant gets the same `projectId`) and its history (same case id). Nothing moves on disk. Refused
before any write: not a namespace admin (403), a sub-case (400, move its root), a destination in another namespace or
the place the case already is (400), an unknown project (404), a case that is running or pending (409). The preview
lists a warning when the case leaves a project (the files and memory of that project it refers to stay there), the direct
members who would lose access, and the ones who would stay as case guests.

A file (not a folder) moves between the namespace files and a project's files (namespace admin), or between two projects
of the same namespace (the admin of both, or a namespace admin). The move is create-only (409 when the destination
exists): the file is copied, then the source deleted, and the copy is removed again if the delete fails, so the file is
never in both places nor in none. The preview lists the cases of the source scope whose messages mention the path (at
most 20 shown, with the total): references in them may no longer work.

## Known limits

- Names are unique per namespace, **hidden private projects included**. Creating or renaming a project to the name of a
  private project the caller cannot see answers 409 with the generic message "This project name is not available in this
  namespace", which does not say the project is private. It still tells a determined member that a project of that name
  exists.
- No deletion or archiving of a project, no notification when added to one, no live refresh of the project list for
  guests (they have no namespace event stream).
- Folders cannot be moved between scopes, and the composer has no `project:` file mention.
- The unread badge of a namespace keeps counting the project cases the user has a direct relation on.
- Agents and integrations cannot be restricted to a project.
