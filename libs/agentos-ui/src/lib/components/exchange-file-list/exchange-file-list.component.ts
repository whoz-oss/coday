import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { ExchangeFileRef, ExchangeScope } from '../../services/exchange-state.service'
import { ExchangeFileRow, ExchangeItemComponent } from '../exchange-item/exchange-item.component'

/**
 * ExchangeFileListComponent — dense vertical list of exchange file rows for one scope.
 *
 * Replaces `ds-entity-list` (a full-page pattern). Per-row actions are rebuilt into an
 * `ExchangeFileRef` using this list's `scope`. Active-row highlight is wired by hand.
 *
 * Loading / empty / error states are owned by the parent section (exchange-drawer); this
 * component only renders the rows it is given. I/O in signals (decision #8).
 */
@Component({
  selector: 'agentos-exchange-file-list',
  standalone: true,
  imports: [ExchangeItemComponent],
  templateUrl: './exchange-file-list.component.html',
  styleUrl: './exchange-file-list.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ExchangeFileListComponent {
  readonly rows = input.required<ExchangeFileRow[]>()
  readonly scope = input.required<ExchangeScope>()
  readonly activeFile = input<ExchangeFileRef | null>(null)
  readonly canWrite = input<boolean>(false)
  /** Paths (of this scope) currently checked by the parent. */
  readonly selectedPaths = input<ReadonlySet<string>>(new Set())
  readonly selectable = input<boolean>(false)
  /** Offers "Extract" on the zip files of the list. */
  readonly canExtract = input<boolean>(false)
  /**
   * The zip archive the rows are the entries of, when the list shows the inside of one: every ref emitted carries it,
   * and only a file opened from the same archive is the active one.
   */
  readonly archive = input<string | null>(null)

  readonly selectionToggled = output<ExchangeFileRef>()
  readonly fileSelected = output<ExchangeFileRef>()
  readonly downloadRequested = output<ExchangeFileRef>()
  readonly extractRequested = output<ExchangeFileRef>()
  readonly deleteRequested = output<ExchangeFileRef>()
  readonly renameRequested = output<ExchangeFileRef>()
  readonly moveRequested = output<ExchangeFileRef>()
  /** "Move to another place…" chosen on a row: the namespace files or a project (#2121). */
  readonly transferRequested = output<ExchangeFileRef>()
  /** Offers "Move to another place…" on every row. */
  readonly transferable = input<boolean>(false)
  /** A drag of a row ended on a target that refused it: the reason. */
  readonly dragRefused = output<string>()
  readonly diffRequested = output<ExchangeFileRef>()

  protected isActive(row: ExchangeFileRow): boolean {
    const active = this.activeFile()
    return (
      active !== null &&
      active.scope === this.scope() &&
      active.path === row.path &&
      (active.archive ?? null) === this.archive()
    )
  }

  /** The reference to a row: its scope and path, and the archive it is inside when there is one. */
  private refOf(row: ExchangeFileRow): ExchangeFileRef {
    const archive = this.archive()
    return archive ? { scope: this.scope(), path: row.path, archive } : { scope: this.scope(), path: row.path }
  }

  protected onView(row: ExchangeFileRow): void {
    if (row.missing) this.onDiff(row)
    else this.fileSelected.emit(this.refOf(row))
  }

  protected onToggle(row: ExchangeFileRow): void {
    this.selectionToggled.emit(this.refOf(row))
  }

  protected onDiff(row: ExchangeFileRow): void {
    this.diffRequested.emit(this.refOf(row))
  }

  protected onDownload(row: ExchangeFileRow): void {
    this.downloadRequested.emit(this.refOf(row))
  }

  protected onExtract(row: ExchangeFileRow): void {
    this.extractRequested.emit(this.refOf(row))
  }

  protected onDelete(row: ExchangeFileRow): void {
    this.deleteRequested.emit(this.refOf(row))
  }

  protected onRename(row: ExchangeFileRow): void {
    this.renameRequested.emit(this.refOf(row))
  }

  protected onMove(row: ExchangeFileRow): void {
    this.moveRequested.emit(this.refOf(row))
  }

  protected onTransfer(row: ExchangeFileRow): void {
    this.transferRequested.emit({ scope: this.scope(), path: row.path })
  }
}
