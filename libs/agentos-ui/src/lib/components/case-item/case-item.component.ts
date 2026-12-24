import { ChangeDetectionStrategy, Component, Input } from '@angular/core'
import { Case, CaseRoleEnum } from '@whoz-oss/agentos-api-client'

/** The drawer list item of a case: its identity, the optional grouping, and the flags of what the caller may do. */
export interface CaseListItem {
  id: string
  name: string
  description?: string
  /** Key of the group the item belongs to (e.g. Favorites). */
  groupKey?: string
  /** Label of that group. */
  groupLabel?: string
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
}

/**
 * CaseItemComponent — maps a Case to the list item shown in the case drawer.
 *
 * Presentational helper: pure mapping, no state, no side effects.
 */
@Component({
  selector: 'agentos-case-item',
  template: '',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class CaseItemComponent {
  @Input({ required: true }) case!: Case

  /** Map a Case to the list item of the case drawer. */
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
    }
  }
}
