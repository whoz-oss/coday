import { ChangeDetectionStrategy, Component, Input } from '@angular/core'
import { Case, CaseRoleEnum } from '@whoz-oss/agentos-api-client'
import { EntityListItem } from '@whoz-oss/design-system'

/**
 * A drawer list item for a case. Extends the shared [EntityListItem] with the
 * case-specific `favorite`, `canDelete` and `canRename` flags (kept off the design-system
 * interface, which only needs `groupKey`/`groupLabel`).
 */
export interface CaseListItem extends EntityListItem {
  /** Per-user favorite flag — drives the Favorites grouping and the star menu action. */
  favorite: boolean
  /**
   * Whether the caller may star this case. Starring needs a direct relation on the case (the server answers 409
   * otherwise), i.e. a `role`. Cases listed through a namespace admin's "All cases" view may have none.
   */
  canStar: boolean
  /** Whether the caller may delete this case (direct ADMIN relation). Gates the delete button. */
  canDelete: boolean
  /** Whether the caller may rename this case. Gates the rename menu action. */
  canRename: boolean
  /** Server-generated summary of the case: matched by the search, shown as tooltip and result subtitle. */
  summary?: string
  /** Display name of the person who shared the case with the caller ("Shared with me" only). */
  sharedBy?: string
}

/**
 * CaseItemComponent — maps a Case to an EntityListItem for use in ds-entity-list.
 *
 * Presentational helper: pure mapping, no state, no side effects.
 * Used as itemTemplate inside CaseDrawerComponent.
 */
@Component({
  selector: 'agentos-case-item',
  template: '',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class CaseItemComponent {
  @Input({ required: true }) case!: Case

  /** Map a Case to the list-item shape expected by ds-entity-list. */
  static toListItem(c: Case): CaseListItem {
    return {
      id: c.id ?? '',
      name: c.title ?? c.id ?? '—',
      description: undefined,
      favorite: c.favorite,
      canStar: c.role != null,
      // Only a direct ADMIN can delete; MEMBER (or no direct relation) cannot.
      canDelete: c.role === CaseRoleEnum.ADMIN,
      // Renaming goes through PUT /api/cases/{id}, gated server-side on Case:WRITE. That is a
      // permission of its own, which today resolves to the same direct ADMIN relation as delete.
      canRename: c.role === CaseRoleEnum.ADMIN,
      summary: c.summary?.trim() || undefined,
      sharedBy: c.sharedBy?.trim() || undefined,
    }
  }
}
