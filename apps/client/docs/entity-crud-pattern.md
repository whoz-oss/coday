# Entity CRUD Pattern (agentos-ui)

Standard pattern for any entity CRUD view in `libs/agentos-ui`. Consistently applied across Namespace, Integration, AiProvider, AiModel, User.

## Files to create

For an entity `Foo`:

```
libs/agentos-ui/src/lib/
  services/
    foo-state.service.ts          # dedicated state service (or foo-admin-state if admin context)
  components/
    foo-list/
      foo-list.component.ts       # smart container
      foo-list.component.html     # ds-section-header + table dsTable
      foo-list.component.scss
    foo-form/
      foo-form.component.ts       # create + edit form
      foo-form.component.html
      foo-form.component.scss
```

There is no `foo-item` card: a row of the list is a row of the table, in the template of the list.

Export new components from `libs/agentos-ui/src/index.ts` only if external access is needed (rare).

## Routes

```typescript
{ path: 'foos',              loadComponent: () => FooListComponent }
{ path: 'foos/new',          loadComponent: () => FooFormComponent }
{ path: 'foos/:fooId/edit',  loadComponent: () => FooFormComponent }
```

All routes carry `canActivate: [agentosReadyGuard]`.

## The list

- **Table**: `table dsTable` with one `tr` per entity. The name cell carries `data-title`, the actions cell `data-actions`; every other cell a `data-label` (the table folds into cards on a narrow screen).
- **Header**: `ds-section-header` (title, description) with the filter and the create button as content.
- **States**: `ds-spinner` while loading, `ds-empty-state` when there is nothing (or nothing matches the filter), `ds-notice` for an error.
- **Row actions**: text buttons (`dsButton variant="ghost"`) for the few frequent actions, `ds-kebab-menu` when there are more, and `agentos-row-delete-action` for the delete.

## Design decisions

**State service vs direct API call**
Components never inject `*ControllerService` directly. Always go through a state service. If an entity is tied to the current user profile, create a separate dedicated service (e.g. `UserStateService` ≠ `UserAdminStateService`).

**`BehaviorSubject refresh$` vs `computed()` on signals**
Existing list containers use `BehaviorSubject<void>` + `switchMap` to trigger a reload after mutations (delete, create). This is the dominant Observable pattern in existing containers. New containers may use signals + explicit `loadAll()` if the state service already exposes signals — both coexist.

**Confirmation before delete**
Two steps in the row: `agentos-row-delete-action` swaps the Delete button for Confirm / Cancel, driven by a `RowDeletionState` of the list (`deletion.request(id)`, `deletion.cancel()`, then the container performs the deletion on `deleteConfirmed`).

**Dual-mode form**
A single `FooFormComponent` handles both create and edit. The mode is determined by the presence of `:fooId` in `ActivatedRoute.snapshot.params`. In edit mode, try to resolve the entity from already-loaded state before making an HTTP call.

## References

- `libs/agentos-ui/src/lib/components/namespace-list/` — full reference example with a section header, a filter and several row actions
- `libs/agentos-ui/src/lib/components/user-list/` — example with signal-based state service
- `libs/agentos-ui/src/lib/components/namespace-prompts/` — a list inside a namespace settings page
- `libs/agentos-ui/src/lib/components/row-delete-action/` — the two-step delete of a row
- `libs/design-system/src/lib/components/kebab-menu/` — `ds-kebab-menu` for action menus
