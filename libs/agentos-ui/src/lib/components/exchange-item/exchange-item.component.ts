import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { ExchangeDirectoryEntry } from '@whoz-oss/agentos-api-client'
import { EntityCardBadge, KebabMenuComponent, KebabMenuItem, StatusComponent } from '@whoz-oss/design-system'
import { GitFileStatus } from '../../services/exchange-environment.service'
import { GIT_FILE_LABELS } from '../../services/exchange-git-tree.utils'
import { formatDate, formatSize, getFileIcon } from '../../services/exchange-content.utils'
import { ExchangeScope, extractFolderName, isZipPath } from '../../services/exchange-state.service'
import { injectCopyFeedback } from '../../services/clipboard.utils'
import { ExchangeDragSource } from '../../services/exchange-drag-drop.utils'
import { ExchangeDraggableDirective } from '../exchange-drag-drop/exchange-draggable.directive'

/** View-model for one dense file row. */
export interface ExchangeFileRow {
  path: string
  filename: string
  meta: string
  icon: string
  badges?: EntityCardBadge[]
  gitStatus?: GitFileStatus
  missing?: boolean
}

/**
 * ExchangeItemComponent — presentational dense row for one exchange file.
 *
 * Selecting the row (click / Enter / Space) requests a preview. Every other action sits in one kebab menu:
 * "copy relative path" and download are always offered; rename, move and delete only for a writable scope
 * (per the scope's server-computed capability). A zip file also offers "Extract" when `canExtract` is set. A deleted
 * (missing) row has no menu. The copied value is
 * `row.path`, which is already relative to the scope root.
 *
 * I/O in signals (decision #8), aligned on `ai-provider-item`.
 */
@Component({
  selector: 'agentos-exchange-item',
  standalone: true,
  imports: [KebabMenuComponent, ExchangeDraggableDirective, StatusComponent],
  templateUrl: './exchange-item.component.html',
  styleUrl: './exchange-item.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ExchangeItemComponent {
  readonly row = input.required<ExchangeFileRow>()
  readonly scope = input.required<ExchangeScope>()
  readonly active = input<boolean>(false)
  readonly canWrite = input<boolean>(false)
  /** Offers the rename button (with `canWrite`). Only the rows of the folder being browsed can be renamed. */
  readonly canRename = input<boolean>(false)
  /** Lets the row be dragged to another folder and offers "Move to…" (with `canWrite`). Not on a missing row. */
  readonly movable = input<boolean>(false)
  /** Offers a checkbox to pick the row (never on a missing, i.e. deleted, row). */
  readonly selectable = input<boolean>(false)
  readonly selected = input<boolean>(false)
  /** Offers "Extract" on a zip file (never on a missing row). The parent sets it for a writable scope. */
  readonly canExtract = input<boolean>(false)
  /**
   * Offers "Move to another place…", which crosses scopes (namespace files and project files). The parent decides from
   * the caller's rights; the server enforces them.
   */
  readonly transferable = input<boolean>(false)

  readonly selectionToggled = output<void>()
  readonly viewRequested = output<void>()
  readonly downloadRequested = output<void>()
  readonly extractRequested = output<void>()
  readonly deleteRequested = output<void>()
  readonly renameRequested = output<void>()
  /** The "Move to…" button was pressed: the parent asks for the destination. */
  readonly moveRequested = output<void>()
  /** "Move to another place…" (the namespace files or a project, #2121): the parent opens the dialog. */
  readonly transferRequested = output<void>()
  /** A drag of this row ended on a target that refused it: the reason. */
  readonly dragRefused = output<string>()
  readonly diffRequested = output<void>()
  protected readonly gitLabels = GIT_FILE_LABELS

  protected readonly canMove = computed(() => this.canWrite() && this.movable() && !this.row().missing)
  protected readonly dragSource = computed<ExchangeDragSource | null>(() =>
    this.canMove() ? { scope: this.scope(), path: this.row().path, directory: false } : null
  )

  private readonly copyFeedback = injectCopyFeedback()
  protected readonly copyState = this.copyFeedback.state
  protected readonly copyFeedbackLabel = computed(() => {
    switch (this.copyState()) {
      case 'copied':
        return 'Path copied'
      case 'failed':
        return 'Copy failed'
      default:
        return ''
    }
  })

  protected readonly menuItems = computed<KebabMenuItem[]>(() => {
    const track = (action: string) => `ExchangeItem-${action}_${this.scope()}:${this.row().path}`
    const items: KebabMenuItem[] = [
      { key: 'copy', label: 'Copy relative path', icon: 'content_copy', track: track('copyPath') },
      { key: 'download', label: 'Download', icon: 'download', track: track('download') },
    ]
    if (this.canExtract() && !this.row().missing && isZipPath(this.row().filename)) {
      items.push({
        key: 'extract',
        label: `Extract to "${extractFolderName(this.row().filename)}/"`,
        icon: 'unarchive',
        track: track('extract'),
      })
    }
    if (this.canWrite() && this.canRename()) {
      items.push({ key: 'rename', label: 'Rename', icon: 'drive_file_rename_outline', track: track('rename') })
    }
    if (this.canMove()) {
      items.push({ key: 'move', label: 'Move to folder…', icon: 'drive_file_move', track: track('move') })
    }
    if (this.transferable() && !this.row().missing) {
      items.push({
        key: 'transfer',
        label: 'Move to another place…',
        icon: 'drive_file_move_rtl',
        track: track('transfer'),
      })
    }
    if (this.canWrite()) {
      items.push(
        { key: 'sep', label: '', variant: 'separator' },
        { key: 'delete', label: 'Delete', icon: 'delete', variant: 'danger', track: track('delete') }
      )
    }
    return items
  })

  protected onMenuAction(key: string): void {
    switch (key) {
      case 'copy':
        this.copyPath()
        break
      case 'download':
        this.downloadRequested.emit()
        break
      case 'extract':
        this.extractRequested.emit()
        break
      case 'rename':
        this.renameRequested.emit()
        break
      case 'move':
        this.moveRequested.emit()
        break
      case 'transfer':
        this.transferRequested.emit()
        break
      case 'delete':
        this.deleteRequested.emit()
        break
    }
  }

  protected copyPath(): void {
    void this.copyFeedback.copy(this.row().path)
  }

  /**
   * The checkbox is controlled by `selected`: it goes back to it at once, and shows the new state only if the
   * parent applies it (the next binding update), so it never shows something the parent refused.
   */
  protected onToggle(event: Event): void {
    const checkbox = event.target as HTMLInputElement
    checkbox.checked = this.selected()
    this.selectionToggled.emit()
  }

  /**
   * Build the row view-model from a directory entry.
   *
   * Size and timestamp are optional on the wire (a directory reports no size), so a file missing
   * either still renders rather than showing `NaN`.
   */
  static toRow(file: ExchangeDirectoryEntry): ExchangeFileRow {
    const parts = [
      file.size !== undefined ? formatSize(file.size) : null,
      file.lastModified ? formatDate(file.lastModified) : null,
    ]
    return {
      path: file.path,
      filename: file.name,
      meta: parts.filter((p) => p !== null).join(' · '),
      icon: getFileIcon(file.name),
    }
  }
}
