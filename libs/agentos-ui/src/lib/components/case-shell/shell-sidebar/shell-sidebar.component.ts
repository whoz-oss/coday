import { WorkspaceView } from '../../../services/case-workspace.service'
import {
  ChangeDetectionStrategy,
  Component,
  computed,
  ElementRef,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core'
import { Case, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { CaseDrawerComponent } from '../../case-drawer/case-drawer.component'
import { ShellUserMenuComponent } from '../shell-user-menu/shell-user-menu.component'
import { AvatarComponent, BlueprintDirective, SegmentedComponent, SegmentedOption } from '@whoz-oss/design-system'
import { CaseListMode } from '../../../services/case-state.service'
import { LIST_MODE_HINT, LIST_MODE_OPTIONS } from '../list-mode-options'
import { NamespaceMenuComponent } from '../namespace-menu/namespace-menu.component'
import { NotificationBellComponent } from '../../notification-bell/notification-bell.component'
import { SHARED_WITH_ME_LABEL } from '../../../services/shared-with-me'

/** Source of the ids of the expanded filter input, for the aria-controls of its toggle. */
let nextSearchInputId = 0

/**
 * ShellSidebarComponent — desktop sidebar.
 *
 * Presentational component responsible for:
 * - Logo + home navigation
 * - User context menu (delegates to ShellUserMenuComponent)
 * - Namespace picker
 * - Case list (delegates to CaseDrawerComponent)
 *
 * All state and navigation logic stays in CaseShellComponent.
 *
 * Compact mode:
 * - Toggled by the chevron pill on the right border
 * - Reduces width to COMPACT_WIDTH (60px) and shows only case initials badges
 * - State is local to this component (no need to bubble up to the shell)
 */
@Component({
  selector: 'agentos-shell-sidebar',
  imports: [
    CaseDrawerComponent,
    ShellUserMenuComponent,
    BlueprintDirective,
    AvatarComponent,
    SegmentedComponent,
    NamespaceMenuComponent,
    NotificationBellComponent,
  ],
  templateUrl: './shell-sidebar.component.html',
  styleUrl: './shell-sidebar.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ShellSidebarComponent {
  protected brandHovered = false

  private static readonly COMPACT_WIDTH = 64

  /** Whether the case drawer is in compact (icons-only) mode. */
  protected readonly isCompact = signal(false)
  /** Filter text for the case list — driven by the search input in the top bar. */
  protected readonly caseFilter = signal('')
  /** Expanded sidebar: whether the filter input is open (it also stays visible while a filter is active). */
  protected readonly searchOpen = signal(false)
  /** The expanded filter input is shown while open or while a filter is active. */
  protected readonly searchVisible = computed(() => this.searchOpen() || !!this.caseFilter())
  /** Id of the expanded filter input, for the aria-controls of its toggle. */
  protected readonly searchInputId = `shell-sidebar-search-${nextSearchInputId++}`

  // Fixed position for the user menu in compact mode
  protected readonly compactMenuTop = signal(0)
  protected readonly compactMenuLeft = signal(0)

  // Compact mode — search overlay (position: fixed, anchored to the right of the rail)
  protected readonly compactSearchOpen = signal(false)
  protected readonly compactSearchTop = signal(0)
  protected readonly compactSearchLeft = signal(0)

  // Compact mode — namespace menu (position: fixed)
  protected readonly compactNsMenuOpen = signal(false)
  protected readonly compactNsMenuTop = signal(0)
  protected readonly compactNsMenuLeft = signal(0)

  private readonly compactSearchInputRef = viewChild<ElementRef<HTMLInputElement>>('compactSearchInput')
  private readonly searchInputRef = viewChild<ElementRef<HTMLInputElement>>('searchInput')

  /** Expanded sidebar: closes (clearing the filter) when the input is visible, opens and focuses it otherwise. */
  protected toggleSearch(): void {
    if (this.searchVisible()) {
      this.closeSearch()
      return
    }
    this.searchOpen.set(true)
    setTimeout(() => this.searchInputRef()?.nativeElement.focus(), 0)
  }

  /** Expanded sidebar: clears the filter and hides the input. */
  protected closeSearch(): void {
    this.caseFilter.set('')
    this.searchOpen.set(false)
  }

  protected onCompactSearchBtnClick(event: MouseEvent): void {
    const rect = (event.currentTarget as HTMLElement).getBoundingClientRect()
    this.compactSearchTop.set(rect.top)
    this.compactSearchLeft.set(rect.right + 8)
    this.compactSearchOpen.update((v) => !v)
    if (!this.compactSearchOpen()) return
    setTimeout(() => this.compactSearchInputRef()?.nativeElement.focus(), 0)
  }

  protected onCompactSearchInput(value: string): void {
    this.caseFilter.set(value)
  }

  protected closeCompactSearch(): void {
    this.compactSearchOpen.set(false)
    // Do not reset caseFilter here — the filter stays active until the user clears it.
  }

  protected clearCompactSearch(): void {
    this.caseFilter.set('')
    this.compactSearchOpen.set(false)
  }

  protected onCompactNsBtnClick(event: MouseEvent): void {
    const rect = (event.currentTarget as HTMLElement).getBoundingClientRect()
    this.compactNsMenuTop.set(rect.top)
    this.compactNsMenuLeft.set(rect.right + 8)
    this.compactNsMenuOpen.update((v) => !v)
  }

  protected closeCompactNsMenu(): void {
    this.compactNsMenuOpen.set(false)
  }

  protected onCompactNsSelected(ns: NamespaceListItem): void {
    this.compactNsMenuOpen.set(false)
    this.namespaceSelected.emit(ns)
  }

  protected onCompactSharedSelected(): void {
    this.compactNsMenuOpen.set(false)
    this.sharedSelected.emit()
  }

  protected onCompactConfigureNamespace(): void {
    this.compactNsMenuOpen.set(false)
    this.configureNamespaceRequested.emit()
  }

  protected onCompactUserBtnClick(event: MouseEvent): void {
    const rect = (event.currentTarget as HTMLElement).getBoundingClientRect()
    // Menu opens upward — anchor to the bottom of the avatar button
    this.compactMenuTop.set(rect.bottom)
    this.compactMenuLeft.set(rect.right + 8)
    this.menuToggled.emit(event)
  }

  protected toggleCompact(): void {
    this.isCompact.update((v) => !v)
  }

  protected nsInitial(name: string | undefined | null): string {
    return (name ?? '?').charAt(0).toUpperCase()
  }

  /**
   * Effective sidebar width:
   * - 0 when sidebar is closed
   * - COMPACT_WIDTH (60px) when in compact mode
   * - sidebarWidth() otherwise
   */
  protected readonly effectiveWidth = computed(() => {
    if (!this.sidebarOpen()) return 0
    return this.isCompact() ? ShellSidebarComponent.COMPACT_WIDTH : this.sidebarWidth()
  })

  // Layout
  readonly sidebarWidth = input.required<number>()
  readonly sidebarOpen = input.required<boolean>()

  // Namespace
  readonly selectedNamespace = input.required<NamespaceListItem | null>()
  readonly namespaces = input.required<NamespaceListItem[]>()
  readonly showNsPicker = input.required<boolean>()
  readonly nsMenuOpen = input.required<boolean>()
  /** Whether the current user may open the settings of the selected namespace. */
  readonly canConfigureNamespace = input(false)
  /** Whether the "Shared with me" view is the open one: the picker then shows it instead of a namespace. */
  readonly sharedView = input(false)
  protected readonly sharedLabel = SHARED_WITH_ME_LABEL

  // Cases
  readonly workspaces = input<Record<string, WorkspaceView>>({})
  readonly cases = input.required<Case[]>()
  readonly activeCaseId = input.required<string | null>()
  /** Whether the compact Mine / All switch is offered (an administrator of a namespace set to SWITCH). */
  readonly canSwitchListMode = input(false)
  readonly listMode = input<CaseListMode>('mine')
  /** Disables the New case buttons: the shell already shows the new case composer. */
  readonly newCaseDisabled = input(false)
  /** Whether the drawer lets the user start a case or a sub-case (not in "Shared with me"). */
  readonly canCreate = input(true)

  protected readonly listModeOptions: ReadonlyArray<SegmentedOption<CaseListMode>> = LIST_MODE_OPTIONS
  protected readonly listModeHint = LIST_MODE_HINT

  // User menu
  readonly userInitials = input.required<string>()
  /** Gravatar URL of the user; the initials are shown when null or when the image cannot be loaded. */
  readonly userAvatarUrl = input<string | null>(null)
  readonly userName = input.required<string>()
  readonly menuOpen = input.required<boolean>()
  readonly isAdmin = input.required<boolean>()
  readonly isDark = input.required<boolean>()
  /** False for a light-only variant: the user menu then hides its light/dark entry. */
  readonly canToggleMode = input(true)
  readonly themeVariant = input.required<string>()
  readonly showToolCalls = input.required<boolean>()

  // Outputs
  readonly collapseRequested = output<void>()
  readonly listModeChanged = output<CaseListMode>()
  readonly homeClicked = output<void>()
  readonly namespaceSelected = output<NamespaceListItem>()
  readonly namespaceStarToggled = output<{ id: string; starred: boolean }>()
  readonly sharedSelected = output<void>()
  readonly nsMenuToggled = output<void>()
  readonly nsMenuClosed = output<Event>()
  readonly configureNamespaceRequested = output<void>()
  readonly caseSelected = output<string>()
  readonly createRequested = output<void>()
  readonly subCaseCreateRequested = output<string>()
  readonly deleteRequested = output<string>()
  readonly killRequested = output<string>()
  readonly starToggled = output<{ id: string; starred: boolean }>()
  readonly renameRequested = output<{ id: string; title: string }>()
  readonly menuToggled = output<MouseEvent>()
  readonly menuClosed = output<Event>()
  readonly navigateTo = output<string>()
  readonly themeToggled = output<void>()
  readonly themeVariantChanged = output<string>()
  readonly toolCallsToggled = output<void>()
}
