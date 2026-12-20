import { CaseGitBadgeComponent } from '../case-workspace/case-git-badge.component'
import { WorkspaceView } from '../../services/case-workspace.service'
import {
  afterRenderEffect,
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  ElementRef,
  inject,
  input,
  output,
  signal,
  TemplateRef,
  viewChild,
  ViewChild,
} from '@angular/core'
import { NgTemplateOutlet } from '@angular/common'
import { CaseStatusGlyphComponent } from '../case-status-glyph/case-status-glyph.component'
import { Case, CaseRoleEnum, CaseStatusEventStatusEnum } from '@whoz-oss/agentos-api-client'
import { ConfirmDialogComponent, KebabMenuComponent, KebabMenuItem } from '@whoz-oss/design-system'
import { CaseItemComponent, CaseListItem } from '../case-item/case-item.component'
import { caseReference, parseCaseReference } from '../../services/case-reference.utils'
import { COPY_FEEDBACK_MS, copyText } from '../../services/clipboard.utils'
import { relativeTime } from '../../utils/relative-time'
import { shortAge } from '../../utils/short-age'
import { CaseVisibility, REVEAL_BATCH, visibleCases } from './case-visibility'

/**
 * A case list item extended with a recursive children list (parent/child cases).
 * Only root nodes are passed to ds-entity-list; children are rendered inline by the
 * itemTemplate. Inherits `favorite`, `canDelete` and `canRename` from [CaseListItem] so each
 * row can render the star toggle and the (ADMIN-gated) rename and delete actions.
 */
export interface CaseTreeItem extends CaseListItem {
  children: CaseTreeItem[]
  canCreateSubCase: boolean
  /** The case is a root: only a root case is moved to a project (its sub-cases go with it). */
  isRoot?: boolean
  status: string
  /**
   * True when a case below this one, at any depth, is RUNNING. The node's own status is not
   * included. Lets a collapsed parent row show that work is going on in its branch.
   */
  hasRunningDescendant: boolean
  /** The case has an unread notification (its title is shown in bold). */
  unread?: boolean
  /** A case below this one, at any depth, is unread: shown on the row while its branch is collapsed. */
  hasUnreadDescendant?: boolean
  /** An agent waits for the user in this case (a question or a confirmation not answered yet). */
  waiting?: boolean
  /** When the case last changed (epoch ms, from `modified`, else `created`): what "just ran" is measured from. */
  lastActivityMs?: number
}

/**
 * How hot a case is: `live` while it runs (or waits to), or while a case below it does; `recent` for a window after its
 * last activity, so that a case that has just finished stays easy to find. Null for the others.
 */
export type CaseHeat = 'live' | 'recent'

/** How long a case stays `recent` after its last activity. */
export const HOT_WINDOW_MS = 5 * 60 * 1000

/** How often the drawer reads the clock again, so that a `recent` row cools down without any other event. */
const HEAT_TICK_MS = 30 * 1000

const NO_UNREAD: ReadonlySet<string> = new Set<string>()

/**
 * CaseDrawerComponent — presentational drawer for the case list.
 *
 * Uses ds-entity-list for the chrome (toolbar, search, create button).
 *
 * Two display modes:
 * - **Tree mode** (no active search): root cases with expandable sub-cases; favorited
 *   cases are promoted to a "Favorites" group at the top.
 * - **Flat mode** (search active): all matching cases at every depth level are shown as a
 *   flat list. Matching is done on title, case ID AND summary.
 *
 * Compact mode (compact input = true):
 * - Hides the ds-entity-list chrome entirely
 * - Shows only a vertical list of case-initials badges
 */
@Component({
  selector: 'agentos-case-drawer',
  imports: [
    NgTemplateOutlet,
    CaseStatusGlyphComponent,
    CaseGitBadgeComponent,
    ConfirmDialogComponent,
    KebabMenuComponent,
  ],
  templateUrl: './case-drawer.component.html',
  styleUrl: './case-drawer.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  host: { '[class.case-drawer--mobile]': 'mobile()' },
})
export class CaseDrawerComponent {
  readonly workspaces = input<Record<string, WorkspaceView>>({})
  readonly cases = input<Case[]>([])
  readonly activeCaseId = input<string | null>(null)
  readonly compact = input<boolean>(false)
  /** External filter query (from the sidebar search input). Overrides internal search when provided. */
  readonly filterQuery = input<string>('')
  /** Ids of the cases with an unread notification: their title is shown in bold. */
  readonly unreadCaseIds = input<ReadonlySet<string>>(NO_UNREAD)
  /**
   * Ids of the cases where an agent waits for the user (a question, a confirmation not answered yet): their marker is a
   * yellow ring that breathes and their right-hand word is "Waiting", whatever their status says.
   */
  readonly waitingCaseIds = input<ReadonlySet<string>>(NO_UNREAD)
  /** Mobile drawer: star and kebab always visible, every other action in the kebab. */
  readonly mobile = input<boolean>(false)
  /**
   * The caller is an admin of the namespace: a root case then offers "Move to…" (project or namespace level, #2121).
   * The server refuses anyone else, so the entry is not offered to them.
   */
  readonly canMoveCases = input<boolean>(false)
  /** Start of the recency window. Null (default): no limit, every root is listed (menu mode, mobile switcher). */
  readonly recencyWindowStart = input<Date | null>(null)
  /** The section is the namespace of the URL: it always lists a floor of recent cases. */
  readonly isActiveNamespace = input<boolean>(false)
  /** "Show N more" clicks so far, owned by the parent. */
  readonly revealedBatches = input<number>(0)
  /**
   * Whether the roots are grouped: Favorites on top, then Today / Yesterday / Previous 7 days / Older. Off, the list is
   * the plain tree, newest first with no group label: the cases of a project node of the sidebar, which is a group
   * already (#2121). Starring still shows on the row.
   */
  readonly grouped = input<boolean>(true)

  readonly caseSelected = output<string>()
  readonly createRequested = output<void>()
  readonly subCaseCreateRequested = output<string>()
  readonly deleteRequested = output<string>()
  readonly killRequested = output<string>()
  readonly starToggled = output<{ id: string; starred: boolean }>()
  readonly renameRequested = output<{ id: string; title: string }>()
  /** "Move to…" chosen on a root case: the host opens the dialog. */
  readonly moveRequested = output<string>()
  readonly showMoreRequested = output<void>()
  readonly showLessRequested = output<void>()

  @ViewChild('caseRowTpl', { static: true }) caseRowTpl!: TemplateRef<{ node: CaseTreeItem; depth: number }>

  /** Current search query, driven by ds-entity-list's searchChanged output. */
  protected readonly searchQuery = signal('')

  /** Active query: external filterQuery takes priority over internal search. */
  protected readonly activeQuery = computed(() => this.filterQuery().trim() || this.searchQuery().trim())

  protected readonly isSearchActive = computed(() => this.activeQuery().length > 0)

  /**
   * Tree rebuilt automatically when cases() changes.
   * Favorited cases are promoted to a "Pinned" group at the top;
   * remaining cases are grouped by recency (Today / Yesterday / Previous 7 days / Older).
   */
  protected readonly rootItems = computed(() => {
    const tree = buildTree(this.cases(), this.unreadCaseIds(), this.waitingCaseIds())
    return this.grouped() ? promoteFavoritesAndGroup(tree, this.modifiedAt()) : tree
  })

  /** Id → `modified ?? created`, the timestamp of the grouping, the ordering and the recency window. */
  private readonly modifiedAt = computed(
    () => new Map(this.cases().map((c) => [c.id ?? '', c.modified ?? c.created ?? '']))
  )

  /**
   * The root cases the tree lists. Without a recency window every root is listed; with one, the rest waits behind the
   * "Show N more" line. Search and the compact rail read [rootItems] and ignore the limit.
   */
  protected readonly limitedRoots = computed((): CaseVisibility<CaseTreeItem> => {
    const windowStart = this.recencyWindowStart()
    if (!windowStart) return { shown: this.rootItems(), hidden: [], latestHiddenAt: null }
    return visibleCases(this.rootItems(), {
      windowStart,
      activeCaseId: this.activeCaseId(),
      isActiveNamespace: this.isActiveNamespace(),
      revealed: this.revealedBatches(),
      modifiedAt: this.modifiedAt(),
    })
  })

  /** Root cases left behind the "Show N more" line. */
  protected readonly hiddenCount = computed(() => this.limitedRoots().hidden.length)

  /** Cases the next "Show N more" click reveals. */
  protected readonly nextBatchSize = computed(() => Math.min(REVEAL_BATCH, this.hiddenCount()))

  /** When the most recent hidden case was last active, for a section that shows nothing else. */
  protected readonly lastActivity = computed(() => {
    const latest = this.limitedRoots().latestHiddenAt
    return latest ? relativeTime(latest) : ''
  })

  /**
   * Root items enriched with initials for the compact rail.
   * When search is active: flat filtered results. Otherwise: date/favorites groups.
   */
  protected readonly compactItems = computed(() => {
    const source = this.isSearchActive() ? this.flatFilteredItems() : this.rootItems()
    return source.map((item, i, arr) => ({
      ...item,
      initials: getInitials(item.name),
      /** Status shown by the compact rail glyph: RUNNING for an active family, see [compactGlyphStatus]. */
      glyphStatus: compactGlyphStatus(item),
      /** How hot the case is, for the ring of its badge in the compact rail. */
      heat: caseHeat(item, this.nowMs()),
      /** True if this item is the first of its group in the compact rail. */
      isFirstInCompactGroup: i === 0 || item.groupKey !== arr[i - 1]?.groupKey,
    }))
  })

  /**
   * Flat list of all cases matching the current search query.
   * Traverses the full tree at every depth level.
   * Matching is done on title AND case ID (case-insensitive).
   * Used in flat mode (search active).
   */
  protected readonly flatFilteredItems = computed((): CaseTreeItem[] => {
    const query = this.activeQuery().toLowerCase()
    if (!query) return []
    return collectMatching(this.rootItems(), query)
  })

  /**
   * Items passed to ds-entity-list:
   * - flat filtered list when search is active
   * - root tree nodes otherwise
   */
  protected readonly displayItems = computed((): CaseTreeItem[] =>
    this.isSearchActive() ? this.flatFilteredItems() : this.limitedRoots().shown
  )

  /**
   * Whether the group labels (Favorites, Today, Yesterday...) are drawn. A label tells the groups apart, so a list
   * holding a lone "Today" draws none: it says nothing the section does not already. A lone older group keeps its label,
   * because "Older" or "Previous 7 days" says the list is stale, and Favorites always keeps its own. Search draws no
   * label (the list is flat there, ordered by the tree and not by group).
   */
  protected readonly showGroupLabels = computed(() => {
    if (this.isSearchActive()) return false
    const keys = new Set(this.displayItems().map((item) => item.groupKey))
    return keys.size > 1 || !keys.has('today')
  })

  /**
   * Ancestors of the active case to auto-expand, recalculated when
   * rootItems() or activeCaseId() changes.
   */
  private readonly autoExpandedIds = computed(() => {
    const id = this.activeCaseId()
    if (!id) return new Set<string>()
    const expanded = new Set<string>()
    findAndCollectAncestors(this.rootItems(), id, expanded)
    return expanded
  })

  /**
   * Explicit user expand/collapse choices (true = expanded, false = collapsed). An entry here
   * overrides the auto-expanded default, so a user CAN collapse an ancestor of the active case
   * (which [autoExpandedIds] would otherwise force open).
   */
  // ---------------------------------------------------------------------------
  // Compact tooltip (position: fixed — escapes the rail's overflow:hidden)
  // ---------------------------------------------------------------------------

  /** Currently hovered item in compact mode — null when tooltip is hidden. */
  protected readonly hoveredCompactItem = signal<
    (typeof this.compactItems extends () => (infer T)[] ? T : never) | null
  >(null)

  /** Fixed tooltip position, computed from the hovered badge's bounding rect. */
  protected readonly tooltipPos = signal<{ top: number; left: number }>({ top: 0, left: 0 })

  /** Case id pending delete confirmation in the compact tooltip. */
  protected readonly compactConfirmingDeleteId = signal<string | null>(null)

  /** Case id pending delete confirmation in expanded mode. */
  protected readonly expandedConfirmingDeleteId = signal<string | null>(null)

  /** Case id pending stop (kill) confirmation in expanded mode. */
  protected readonly expandedConfirmingKillId = signal<string | null>(null)

  protected onCompactBadgeEnter(event: MouseEvent, item: ReturnType<typeof this.compactItems>[number]): void {
    const rect = (event.currentTarget as HTMLElement).getBoundingClientRect()
    this.tooltipPos.set({ top: rect.top + rect.height / 2, left: rect.right + 8 })
    this.hoveredCompactItem.set(item)
    // Reset confirmation when hovering a different case
    if (this.compactConfirmingDeleteId() !== item.id) {
      this.compactConfirmingDeleteId.set(null)
    }
  }

  protected onCompactBadgeLeave(event: MouseEvent): void {
    // The CSS bridge (::before) covers the gap — also check via relatedTarget
    const related = event.relatedTarget as HTMLElement | null
    if (related?.closest('.case-drawer-compact__tooltip-fixed')) return
    // Small delay to let the mouse cross the gap between badge and tooltip
    setTimeout(() => {
      if (!this._mouseOnTooltip) this.hoveredCompactItem.set(null)
    }, 80)
  }

  protected onTooltipLeave(event: MouseEvent): void {
    this._mouseOnTooltip = false
    const related = event.relatedTarget as HTMLElement | null
    if (related?.closest('.case-drawer-compact__badge')) return
    this.hoveredCompactItem.set(null)
  }

  protected onTooltipEnter(): void {
    this._mouseOnTooltip = true
  }

  private _mouseOnTooltip = false

  protected readonly expandOverrides = signal(new Map<string, boolean>())

  // ---------------------------------------------------------------------------
  // Inline rename
  // ---------------------------------------------------------------------------

  /**
   * Case currently renamed inline, keyed by ID rather than by node: [rootItems] rebuilds every
   * tree node whenever cases() changes (which the optimistic title patch does), so a node
   * reference would go stale mid-edit.
   */
  protected readonly editingCaseId = signal<string | null>(null)

  /** Draft title being typed. */
  protected readonly editingTitle = signal('')

  /** Validation message shown under the input, null while the draft is valid. */
  protected readonly renameError = signal<string | null>(null)

  /** Title the editor was seeded with, used to skip a no-op rename. */
  private renameOriginal = ''

  /**
   * A case appears on exactly one row, so one edited case means one input and a singular query
   * is enough. That holds only because the row template does not recurse into children while a
   * search is active, where the flattened list already contains every matching descendant.
   */
  private readonly renameInput = viewChild<ElementRef<HTMLInputElement>>('renameInput')

  /** Case whose draft has already been pre-selected, so a re-render does not re-select it. */
  private selectedForId: string | null = null

  constructor() {
    const destroyRef = inject(DestroyRef)
    destroyRef.onDestroy(() => clearTimeout(this.copyAnnouncementTimer))
    const heatTick = setInterval(() => this.nowMs.set(Date.now()), HEAT_TICK_MS)
    destroyRef.onDestroy(() => clearInterval(heatTick))
    afterRenderEffect((onCleanup) => {
      const id = this.editingCaseId()
      if (!id) return

      const input = this.renameInput()?.nativeElement
      if (!input) {
        // The edited row is no longer rendered: the search filter hid it, compact mode replaced
        // the tree by the badge rail, the case was deleted, or an ancestor collapsed because the
        // active case changed. Angular destroys the view without firing (blur), so the draft
        // would otherwise survive and the editor would re-open on stale state later.
        this.cancelRename()
        return
      }

      // setTimeout rather than a microtask: the rename button lives in the row's hover actions,
      // and with zone.js the tick runs synchronously between the listeners of a single click
      // dispatch. Only a macrotask is guaranteed to land after the whole dispatch has settled.
      const timer = setTimeout(() => {
        input.focus()
        // Pre-select on a genuine open only. The row's view is recreated whenever the tree
        // regroups (starring another case moves rows between groups), and re-selecting there
        // would make the next keystroke wipe a half-typed draft.
        if (this.selectedForId !== id) {
          input.select()
          this.selectedForId = id
        }
      })
      onCleanup(() => clearTimeout(timer))
    })
  }

  protected isExpanded(id: string): boolean {
    return this.expandOverrides().get(id) ?? this.autoExpandedIds().has(id)
  }

  /** The clock the heat of the rows is read against, moved on by a timer (see [HEAT_TICK_MS]). */
  private readonly nowMs = signal(Date.now())

  /** How hot a row is: see [caseHeat]. Reads the clock signal, so a row cools down by itself. */
  protected heat(node: Pick<CaseTreeItem, 'status' | 'hasRunningDescendant' | 'lastActivityMs'>): CaseHeat | null {
    return caseHeat(node, this.nowMs())
  }

  /** The word at the right end of a desktop row: see [caseRowMeta]. Reads the clock signal too. */
  protected rowMeta(
    node: Pick<CaseTreeItem, 'status' | 'hasRunningDescendant' | 'lastActivityMs' | 'waiting'>
  ): CaseRowMeta | null {
    return caseRowMeta(node, this.nowMs())
  }

  /** Whether a row's title is bold: the case is unread, or a case below it is while the branch is collapsed. */
  protected isUnread(node: Pick<CaseTreeItem, 'id' | 'unread' | 'hasUnreadDescendant'>): boolean {
    return !!node.unread || (!!node.hasUnreadDescendant && !this.isExpanded(node.id))
  }

  protected toggleExpand(event: Event, id: string): void {
    event.stopPropagation()
    const nextExpanded = !this.isExpanded(id)
    this.expandOverrides.update((map) => {
      const next = new Map(map)
      next.set(id, nextExpanded)
      return next
    })
  }

  /** Called from ShellSidebarComponent’s search input via the filterQuery input. */
  protected onSearchChanged(query: string): void {
    this.searchQuery.set(query)
  }

  /**
   * Returns true if this item is the first in its group (so we render the group label above it).
   * Compares groupKey with the previous item in the flat display list.
   */
  protected isFirstInGroup(item: CaseTreeItem, list: CaseTreeItem[]): boolean {
    const idx = list.indexOf(item)
    if (idx === 0) return !!item.groupKey
    return item.groupKey !== list[idx - 1]?.groupKey
  }

  protected onItemSelected(id: string): void {
    this.caseSelected.emit(id)
  }

  protected onCreateRequested(): void {
    this.createRequested.emit()
  }

  protected onDeleteRequested(id: string): void {
    this.deleteRequested.emit(id)
  }

  protected onKillRequested(id: string): void {
    this.killRequested.emit(id)
  }

  /** Open the inline editor on a row, seeded with its current label. */
  protected startRename(node: CaseTreeItem): void {
    this.renameOriginal = node.name
    this.editingTitle.set(node.name)
    this.renameError.set(null)
    this.selectedForId = null
    this.editingCaseId.set(node.id)
  }

  protected onRenameInput(value: string): void {
    this.editingTitle.set(value)
    if (this.renameError()) this.renameError.set(null)
  }

  protected onRenameKeydown(event: KeyboardEvent): void {
    if (event.key === 'Enter') {
      event.preventDefault()
      event.stopPropagation()
      this.commitRename()
    } else if (event.key === 'Escape') {
      event.preventDefault()
      event.stopPropagation()
      this.cancelRename()
    }
  }

  /**
   * Blur commits a valid draft and discards an invalid one: leaving the row stuck in edit mode,
   * showing an error under an unfocused input, would be worse. Enter is the path that surfaces
   * the error and keeps the focus so the user can fix the draft.
   *
   * Bails out when the blur came from the whole window being deactivated (alt-tab, browser
   * chrome), which would otherwise persist a half-typed name. That case is told apart by the
   * input still being document.activeElement: a real focus move updates it, a window
   * deactivation does not. The browser refocuses the input on return, so the edit carries on.
   */
  protected onRenameBlur(): void {
    if (!this.editingCaseId()) return
    if (this.renameInput()?.nativeElement === document.activeElement) return
    if (caseTitleError(this.editingTitle().trim())) this.cancelRename()
    else this.commitRename()
  }

  /**
   * Validate the draft and emit the rename. Idempotent by construction: the first call clears
   * [editingCaseId], so the blur that follows an Enter (or a second Enter) is a no-op.
   */
  protected commitRename(): void {
    const id = this.editingCaseId()
    if (!id) return
    const title = this.editingTitle().trim()
    const error = caseTitleError(title)
    if (error) {
      this.renameError.set(error)
      return
    }
    this.editingCaseId.set(null)
    this.renameError.set(null)
    // Unchanged title: nothing to persist, so no request.
    if (title === this.renameOriginal) return
    this.renameRequested.emit({ id, title })
  }

  protected cancelRename(): void {
    this.editingCaseId.set(null)
    this.editingTitle.set('')
    this.renameError.set(null)
  }

  /** Case whose rename was chosen in the kebab menu, started once the menu has closed (see [onMenuClosed]). */
  private pendingRename: CaseTreeItem | null = null

  /** Stop or delete waiting for explicit confirmation from the mobile action menu. */
  protected readonly pendingConfirm = signal<{ kind: 'stop' | 'delete'; id: string; name: string } | null>(null)

  protected readonly pendingConfirmTitle = computed(() =>
    this.pendingConfirm()?.kind === 'stop' ? 'Stop this case?' : 'Delete this case?'
  )

  protected readonly pendingConfirmMessage = computed(() => {
    const pending = this.pendingConfirm()
    if (!pending) return ''
    return pending.kind === 'stop'
      ? 'The agent will be stopped immediately. Any running sub-cases will also be terminated and the current turn will be lost. The case history and files are preserved — you can reopen the case afterwards.'
      : `"${pending.name}" and its history will be deleted. This cannot be undone.`
  })

  protected readonly pendingConfirmLabel = computed(() =>
    this.pendingConfirm()?.kind === 'stop' ? 'Stop case' : 'Delete case'
  )

  /** What a row offers, from the caller's rights, the case status and the display mode. */
  protected rowActions(node: CaseTreeItem): CaseRowActions {
    return caseRowActions(node, this.mobile(), this.canMoveCases())
  }

  /** Entries of the kebab menu of a row, in display order. */
  protected menuItemsFor(node: CaseTreeItem): KebabMenuItem[] {
    const actions = this.rowActions(node).menu
    const safe = actions.filter((action) => action !== 'stop' && action !== 'delete')
    const danger = actions.filter((action) => action === 'stop' || action === 'delete')
    const itemFor = (action: CaseRowAction): KebabMenuItem | null => {
      if (action === 'star') {
        return {
          key: 'star',
          label: node.favorite ? 'Remove from favorites' : 'Add to favorites',
          icon: node.favorite ? 'star' : 'star_border',
          track: 'CaseDrawer-star',
        }
      }
      return MENU_ITEMS[action] ?? null
    }
    const safeItems = safe.map(itemFor).filter((item): item is KebabMenuItem => item !== null)
    const dangerItems = danger.map(itemFor).filter((item): item is KebabMenuItem => item !== null)
    const separator: KebabMenuItem[] =
      this.mobile() && safeItems.length > 0 && dangerItems.length > 0
        ? [{ key: 'sep', label: '', variant: 'separator' }]
        : []
    return [...safeItems, ...separator, ...dangerItems]
  }

  protected onMenuAction(node: CaseTreeItem, action: string): void {
    switch (action) {
      case 'subCase':
        if (node.canCreateSubCase) this.subCaseCreateRequested.emit(node.id)
        break
      case 'star':
        if (this.mobile() && node.canStar) this.onStarToggled(node)
        break
      case 'rename':
        // Not started here: the menu gives the focus back to its trigger when it closes, which would
        // blur the editor at once and commit it. See [onMenuClosed].
        if (node.canRename) this.pendingRename = node
        break
      case 'copyId':
        this.copyCaseId(node.id)
        break
      case 'move':
        if (this.canMoveCases() && node.isRoot) this.moveRequested.emit(node.id)
        break
      case 'stop':
        if (node.canDelete) {
          if (this.mobile()) this.pendingConfirm.set({ kind: 'stop', id: node.id, name: node.name })
          else this.askKill(node.id)
        }
        break
      case 'delete':
        if (node.canDelete) {
          if (this.mobile()) this.pendingConfirm.set({ kind: 'delete', id: node.id, name: node.name })
          else this.askDelete(node.id)
        }
        break
    }
  }

  /** What the live region says about the last "Copy case ID": empty at rest, cleared after [COPY_FEEDBACK_MS]. */
  protected readonly copyAnnouncement = signal('')
  private copyAnnouncementTimer: ReturnType<typeof setTimeout> | undefined

  /** Copies the reference of a case (`agentos://case/<uuid>`), the one an agent or a message turns into a link. */
  private copyCaseId(caseId: string): void {
    void copyText(caseReference(caseId)).then((ok) => {
      this.copyAnnouncement.set(ok ? 'Case ID copied' : 'Copy failed')
      clearTimeout(this.copyAnnouncementTimer)
      this.copyAnnouncementTimer = setTimeout(() => this.copyAnnouncement.set(''), COPY_FEEDBACK_MS)
    })
  }

  /** The kebab menu closed, its focus restore included: a rename chosen in it can now open its editor. */
  protected onMenuClosed(): void {
    const node = this.pendingRename
    this.pendingRename = null
    if (node) this.startRename(node)
  }

  /** Opens the inline stop confirmation of a row, closing any delete confirmation. */
  protected askKill(id: string): void {
    this.expandedConfirmingDeleteId.set(null)
    this.expandedConfirmingKillId.set(id)
  }

  /** Opens the inline delete confirmation of a row, closing any stop confirmation. */
  protected askDelete(id: string): void {
    this.expandedConfirmingKillId.set(null)
    this.expandedConfirmingDeleteId.set(id)
  }

  /** Whether a row waits for the answer to a stop or delete confirmation. */
  protected isConfirming(id: string): boolean {
    return this.expandedConfirmingKillId() === id || this.expandedConfirmingDeleteId() === id
  }

  protected onConfirmPending(): void {
    const pending = this.pendingConfirm()
    this.pendingConfirm.set(null)
    if (!pending) return
    if (pending.kind === 'stop') this.onKillRequested(pending.id)
    else this.onDeleteRequested(pending.id)
  }

  protected onCancelPending(): void {
    this.pendingConfirm.set(null)
  }

  protected onStarToggled(item: CaseListItem): void {
    // Emit the desired state; CaseStateService applies the optimistic flip on the list signal,
    // which rebuilds the tree (and re-groups favorites) reactively.
    this.starToggled.emit({ id: item.id, starred: !item.favorite })
  }

  // Exposed to the template for use in @switch / [class] bindings
  protected readonly Status = CaseStatusEventStatusEnum

  /**
   * What the row shows of the tree and the status: chevron, glyph status (shown before the title, nothing for
   * IDLE). Expanded means the children are rendered under the row, which never happens in search mode (the list is
   * flat there).
   */
  protected rowLead(node: CaseTreeItem): CaseRowLead {
    return caseRowLead(node, !this.isSearchActive() && this.isExpanded(node.id))
  }
}

/** Whether a row shows the running spinner: the case itself runs, or a case below it does. */
export function showsActivity(node: Pick<CaseTreeItem, 'status' | 'hasRunningDescendant'>): boolean {
  return node.status === CaseStatusEventStatusEnum.RUNNING || node.hasRunningDescendant
}

/**
 * How hot a case is at [nowMs]: `live` when it is RUNNING or PENDING or a case below it runs, `recent` when it last
 * changed less than [windowMs] ago, null otherwise. `modified` moves with every save of the case (a status change, but
 * a rename too), so a case just renamed also reads as recent for the window: a cheap, stateless signal, kept over a
 * persisted "finished at" that the API does not carry.
 */
export function caseHeat(
  node: Pick<CaseTreeItem, 'status' | 'hasRunningDescendant' | 'lastActivityMs'>,
  nowMs: number,
  windowMs: number = HOT_WINDOW_MS
): CaseHeat | null {
  if (
    node.status === CaseStatusEventStatusEnum.RUNNING ||
    node.status === CaseStatusEventStatusEnum.PENDING ||
    node.hasRunningDescendant
  ) {
    return 'live'
  }
  return node.lastActivityMs !== undefined && nowMs - node.lastActivityMs <= windowMs ? 'recent' : null
}

/** The word at the right end of a desktop row, and how it is coloured. */
export interface CaseRowMeta {
  text: string
  /** `accent`: the case is live or has just ran. `warn`: it waits for the user. `error`. `plain`: everything else. */
  tone: 'accent' | 'warn' | 'error' | 'plain'
}

/**
 * What a row says on its right, in one short word. A status that needs the user wins (`Error`, `Stopped`, `Waiting`),
 * then `live` for a case that runs or has a case below it that runs, then its age (`4m`, `1d`), in the accent colour
 * while it is inside [windowMs] (it has just ran) and quiet after. Null when the case has no readable date.
 */
export function caseRowMeta(
  node: Pick<CaseTreeItem, 'status' | 'hasRunningDescendant' | 'lastActivityMs' | 'waiting'>,
  nowMs: number,
  windowMs: number = HOT_WINDOW_MS
): CaseRowMeta | null {
  if (node.status === CaseStatusEventStatusEnum.ERROR) return { text: 'Error', tone: 'error' }
  if (node.status === CaseStatusEventStatusEnum.KILLED) return { text: 'Stopped', tone: 'plain' }
  if (node.status === CaseStatusEventStatusEnum.PENDING || awaitedStatus(node) === CaseStatusEventStatusEnum.PENDING) {
    return { text: 'Waiting', tone: 'warn' }
  }
  if (node.status === CaseStatusEventStatusEnum.RUNNING || node.hasRunningDescendant) {
    return { text: 'live', tone: 'accent' }
  }
  if (node.lastActivityMs === undefined) return null
  const elapsed = nowMs - node.lastActivityMs
  return { text: shortAge(elapsed), tone: elapsed <= windowMs ? 'accent' : 'plain' }
}

export type CaseRowAction = 'subCase' | 'star' | 'rename' | 'move' | 'copyId' | 'stop' | 'delete'

export interface CaseRowActions {
  /** Buttons of the inline bar, in display order (the kebab, when the menu is not empty, comes after them). */
  bar: CaseRowAction[]
  /** Entries of the kebab menu, in display order. */
  menu: CaseRowAction[]
}

/**
 * What a case row offers, from the caller's rights and the case status. The status only decides where Stop goes
 * (bar when RUNNING on desktop) and whether it exists (never on KILLED / ERROR).
 *
 * Desktop: star, Stop (RUNNING only) and delete in the bar, the other actions in the menu. Mobile: every action in
 * the menu so the row has one clear, consistently sized touch target. Copy case ID is in the menu of every row, whatever
 * the rights of the caller: reading a case is enough to hand its reference to an agent.
 */
export function caseRowActions(
  node: Pick<CaseTreeItem, 'status' | 'canStar' | 'canDelete' | 'canRename' | 'canCreateSubCase' | 'isRoot'>,
  mobile: boolean,
  canMove = false
): CaseRowActions {
  const running = node.status === CaseStatusEventStatusEnum.RUNNING
  const canStop =
    node.canDelete &&
    node.status !== CaseStatusEventStatusEnum.KILLED &&
    node.status !== CaseStatusEventStatusEnum.ERROR
  const canMoveThis = canMove && node.isRoot === true

  const bar: CaseRowAction[] = []
  const menu: CaseRowAction[] = []
  if (mobile) {
    if (node.canCreateSubCase) menu.push('subCase')
    if (node.canStar) menu.push('star')
    if (node.canRename) menu.push('rename')
    if (canMoveThis) menu.push('move')
    menu.push('copyId')
    if (canStop) menu.push('stop')
    if (node.canDelete) menu.push('delete')
  } else {
    if (node.canStar) bar.push('star')
    if (canStop && running) bar.push('stop')
    if (node.canDelete) bar.push('delete')
    if (node.canCreateSubCase) menu.push('subCase')
    if (node.canRename) menu.push('rename')
    if (canMoveThis) menu.push('move')
    menu.push('copyId')
    if (canStop && !running) menu.push('stop')
  }
  return { bar, menu }
}

/** Kebab entry of each action that can sit in the menu. */
const MENU_ITEMS: Partial<Record<CaseRowAction, KebabMenuItem>> = {
  subCase: { key: 'subCase', label: 'Create sub-case', icon: 'subdirectory_arrow_right', track: 'CaseDrawer-subCase' },
  rename: { key: 'rename', label: 'Rename', icon: 'edit', track: 'CaseDrawer-rename' },
  move: { key: 'move', label: 'Move to…', icon: 'drive_file_move', track: 'CaseDrawer-move' },
  copyId: { key: 'copyId', label: 'Copy case ID', icon: 'content_copy', track: 'CaseDrawer-copyId' },
  stop: { key: 'stop', label: 'Stop case', icon: 'cancel', variant: 'danger', track: 'CaseDrawer-stop' },
  delete: { key: 'delete', label: 'Delete case', icon: 'delete', variant: 'danger', track: 'CaseDrawer-delete' },
}

/**
 * Status the compact rail glyph shows: RUNNING for an active family, unless the root ended in
 * ERROR or KILLED (those stay visible).
 */
export function compactGlyphStatus(node: Pick<CaseTreeItem, 'status' | 'hasRunningDescendant'>): string {
  const ended = node.status === CaseStatusEventStatusEnum.ERROR || node.status === CaseStatusEventStatusEnum.KILLED
  return !ended && showsActivity(node) ? CaseStatusEventStatusEnum.RUNNING : node.status
}

/**
 * Status the glyph of an expanded-list row shows. A leaf, or a parent whose children are shown, shows its own
 * status. A collapsed parent shows the status of its family, the compact rail rule: RUNNING while a case below it
 * runs, unless the parent itself ended in ERROR or KILLED (those stay visible).
 */
export function rowGlyphStatus(
  node: Pick<CaseTreeItem, 'status' | 'hasRunningDescendant' | 'children' | 'waiting'>,
  expanded: boolean
): string {
  // An agent that waits for the user shows the waiting marker, unless the case ended (ERROR, KILLED) or runs again.
  const ownStatus = awaitedStatus(node)
  return node.children.length && !expanded ? compactGlyphStatus({ ...node, status: ownStatus }) : ownStatus
}

/**
 * The status a row shows for itself: PENDING (the waiting marker) while an agent waits for the user in a case that is idle,
 * else the status of the case. A case that runs, ended or is held back keeps its own status, which says more.
 */
export function awaitedStatus(node: Pick<CaseTreeItem, 'status' | 'waiting'>): string {
  return node.waiting && node.status === CaseStatusEventStatusEnum.IDLE
    ? CaseStatusEventStatusEnum.PENDING
    : node.status
}

/** Tree and status shown by an expanded-list row: the chevron at the start, then the glyph, before the title. */
export interface CaseRowLead {
  /** The row has a chevron (the case has children). A leaf has none and no placeholder. */
  toggle: boolean
  /** Status of the glyph: [rowGlyphStatus]. */
  status: string
  /** False for IDLE: no glyph is rendered (no reserved column; the title start does not depend on it). */
  glyph: boolean
}

export function caseRowLead(
  node: Pick<CaseTreeItem, 'status' | 'hasRunningDescendant' | 'children' | 'waiting'>,
  expanded: boolean
): CaseRowLead {
  const status = rowGlyphStatus(node, expanded)
  return { toggle: node.children.length > 0, status, glyph: status !== CaseStatusEventStatusEnum.IDLE }
}

/** Longest title a user may set, matching the legacy thread rename input. */
const MAX_CASE_TITLE_LENGTH = 200

/**
 * Validation message for an already-trimmed case title, or null when it is valid.
 *
 * Empty is rejected outright: the server accepts it (PUT /api/cases/{id} does
 * `resource.title ?: existing.title`, a null-guard only) and a blank title makes it re-trigger
 * LLM auto-naming on every subsequent message.
 */
function caseTitleError(title: string): string | null {
  if (!title) return 'Name cannot be empty'
  if (title.length > MAX_CASE_TITLE_LENGTH) return `Name is too long (max ${MAX_CASE_TITLE_LENGTH} characters)`
  return null
}

/**
 * Extract initials from a case title.
 * Takes the first letter of each of the first two words, uppercased.
 * Falls back to the first two characters of the string if only one word.
 * Examples:
 *   'Block deep work'   -> 'BD'
 *   'Q3 travel policy'  -> 'QT'
 *   'sync'              -> 'SY'
 */
function getInitials(name: string): string {
  const words = name.trim().split(/\s+/).filter(Boolean)
  const first = words[0]?.[0] ?? ''
  const second = words[1]?.[0] ?? words[0]?.[1] ?? ''
  return (first + second).toUpperCase()
}

/** The epoch ms of an ISO timestamp, or undefined when it is absent or unreadable. */
function toEpochMs(timestamp: string | undefined | null): number | undefined {
  const ms = timestamp ? Date.parse(timestamp) : Number.NaN
  return Number.isNaN(ms) ? undefined : ms
}

/**
 * Build a tree of CaseTreeItem from a flat Case list, sorted newest first at every level.
 * Uses `modified` (falling back to `created`) so the list reflects recent activity.
 */
function buildTree(
  cases: Case[],
  unreadIds: ReadonlySet<string> = NO_UNREAD,
  waitingIds: ReadonlySet<string> = NO_UNREAD
): CaseTreeItem[] {
  const allIds = new Set(cases.map((c) => c.id ?? ''))
  const modifiedAt = new Map(cases.map((c) => [c.id ?? '', c.modified ?? c.created ?? '']))

  // Reuse the shared mapping so each node carries name, favorite and canDelete; store the
  // case ID in description so search (and ds-entity-list's filter) also match on it.
  const toNode = (c: Case): CaseTreeItem => ({
    ...CaseItemComponent.toListItem(c),
    description: c.id ?? '',
    status: c.status ?? 'IDLE',
    canCreateSubCase: !c.parentCaseId && c.role === CaseRoleEnum.ADMIN,
    isRoot: !c.parentCaseId,
    children: [],
    hasRunningDescendant: false,
    unread: unreadIds.has(c.id ?? ''),
    waiting: waitingIds.has(c.id ?? ''),
    hasUnreadDescendant: false,
    lastActivityMs: toEpochMs(c.modified ?? c.created),
  })

  const nodeMap = new Map<string, CaseTreeItem>()
  for (const c of cases) {
    nodeMap.set(c.id ?? '', toNode(c))
  }

  const roots: CaseTreeItem[] = []
  for (const c of cases) {
    const node = nodeMap.get(c.id ?? '')!
    const parentId = c.parentCaseId
    if (parentId && allIds.has(parentId)) {
      nodeMap.get(parentId)!.children.push(node)
    } else {
      roots.push(node)
    }
  }

  const sortDesc = (items: CaseTreeItem[]): CaseTreeItem[] =>
    items
      .sort((a, b) => ((modifiedAt.get(b.id) ?? '') > (modifiedAt.get(a.id) ?? '') ? 1 : -1))
      .map((item) => {
        const children = sortDesc(item.children)
        const hasRunningDescendant = children.some(
          (child) => child.status === CaseStatusEventStatusEnum.RUNNING || child.hasRunningDescendant
        )
        const hasUnreadDescendant = children.some((child) => child.unread || child.hasUnreadDescendant)
        return { ...item, children, hasRunningDescendant, hasUnreadDescendant }
      })

  return sortDesc(roots)
}

/**
 * Promote favorited cases to a "Favorites" group at the top, then group remaining
 * cases by recency (only when favorites exist): Today / Yesterday / Previous 7 days / Older.
 */
function promoteFavoritesAndGroup(roots: CaseTreeItem[], modifiedAt: Map<string, string>): CaseTreeItem[] {
  const favorites: CaseTreeItem[] = []
  const remaining: CaseTreeItem[] = []
  for (const root of roots) {
    const kept = liftFavoriteSubtrees(root, favorites)
    if (kept) remaining.push(kept)
  }

  // Label favorites
  for (const node of favorites) {
    node.groupKey = 'favorites'
    node.groupLabel = 'Favorites'
  }

  const now = new Date()
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate())
  const startOfYesterday = new Date(startOfToday.getTime() - 86400000)
  const start7Days = new Date(startOfToday.getTime() - 6 * 86400000)

  for (const node of remaining) {
    const ts = modifiedAt.get(node.id) ?? ''
    const d = ts ? new Date(ts) : null
    if (d && d >= startOfToday) {
      node.groupKey = 'today'
      node.groupLabel = 'Today'
    } else if (d && d >= startOfYesterday) {
      node.groupKey = 'yesterday'
      node.groupLabel = 'Yesterday'
    } else if (d && d >= start7Days) {
      node.groupKey = 'week'
      node.groupLabel = 'Previous 7 days'
    } else {
      node.groupKey = 'older'
      node.groupLabel = 'Older'
    }
  }

  return [...favorites, ...remaining]
}

/**
 * Split [node] (assumed to have no favorited ancestor) between the Favorites group and the
 * remaining tree. A favorited node is lifted whole — with its entire subtree, so favorited
 * descendants stay nested under it instead of being promoted to the same level — and removed
 * from the remaining tree (returns null). A non-favorited node stays in the remaining tree,
 * with any favorited sub-branches lifted out of it.
 */
function liftFavoriteSubtrees(node: CaseTreeItem, favorites: CaseTreeItem[]): CaseTreeItem | null {
  if (node.favorite) {
    favorites.push({ ...node })
    return null
  }
  const remainingChildren: CaseTreeItem[] = []
  for (const child of node.children) {
    const kept = liftFavoriteSubtrees(child, favorites)
    if (kept) remainingChildren.push(kept)
  }
  return { ...node, children: remainingChildren }
}

/**
 * Whether a case (its displayed name, id or summary) contains the query, case-insensitively. [lowerCaseQuery] is
 * already lower-cased by the caller. Shared by the drawer search and the namespace sections filter, so both agree.
 */
export function caseMatchesQuery(
  item: { name: string; id: string; summary?: string | null },
  lowerCaseQuery: string
): boolean {
  // A pasted reference (`agentos://case/<uuid>`) finds the case by its id, like the bare id does.
  const referenced = parseCaseReference(lowerCaseQuery)
  if (referenced) return item.id.toLowerCase() === referenced
  return (
    item.name.toLowerCase().includes(lowerCaseQuery) ||
    item.id.toLowerCase().includes(lowerCaseQuery) ||
    (item.summary?.toLowerCase().includes(lowerCaseQuery) ?? false)
  )
}

/**
 * Recursively collect all tree nodes (at any depth) whose name, id or summary
 * contains the given query string (case-insensitive).
 * Returns a flat list — hierarchy is not preserved in search results.
 */
function collectMatching(nodes: CaseTreeItem[], query: string): CaseTreeItem[] {
  return nodes.reduce<CaseTreeItem[]>((acc, node) => {
    if (caseMatchesQuery(node, query)) acc.push(node)
    if (node.children.length) acc.push(...collectMatching(node.children, query))
    return acc
  }, [])
}

function findAndCollectAncestors(nodes: CaseTreeItem[], targetId: string, acc: Set<string>): boolean {
  for (const node of nodes) {
    if (node.id === targetId) return true
    if (node.children.length && findAndCollectAncestors(node.children, targetId, acc)) {
      acc.add(node.id)
      return true
    }
  }
  return false
}
