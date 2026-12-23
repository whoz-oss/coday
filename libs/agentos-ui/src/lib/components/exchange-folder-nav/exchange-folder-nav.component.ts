import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { ButtonDirective } from '@whoz-oss/design-system'
import { ExchangeLocation, ExchangePathSegment, ExchangeScope } from '../../services/exchange-state.service'
import { ExchangeDropTarget } from '../../services/exchange-drag-drop.utils'
import {
  ExchangeDropTargetDirective,
  ExchangeFilesDrop,
  ExchangeMoveDrop,
} from '../exchange-drag-drop/exchange-drop-target.directive'

/**
 * ExchangeFolderNavComponent — "where am I, and how do I go back" bar of a file-exchange section.
 *
 * Shows an explicit Back button (to the parent folder) next to the breadcrumb. The last crumb is the
 * current folder: it is a label, not a link. Emits the location to navigate to (empty path = scope root); a crumb
 * inside a zip archive carries the archive, and takes no drop since an archive is read-only.
 *
 * Presentational, OnPush, I/O in signals.
 */
@Component({
  selector: 'agentos-exchange-folder-nav',
  imports: [ButtonDirective, ExchangeDropTargetDirective],
  templateUrl: './exchange-folder-nav.component.html',
  styleUrl: './exchange-folder-nav.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ExchangeFolderNavComponent {
  /** Path of the folder being browsed, root first. Empty when at the scope root. */
  readonly breadcrumb = input.required<ExchangePathSegment[]>()

  /** A folder, or the scope root (empty path), was chosen; [ExchangeLocation.archive] is set inside a zip archive. */
  readonly navigated = output<ExchangeLocation>()
  /** Scope the breadcrumb belongs to: without it, the Back button and the crumbs take no drop. */
  readonly scope = input<ExchangeScope | null>(null)
  readonly canWrite = input<boolean>(false)
  /** An item of the drawer was dropped on Back or a crumb. */
  readonly moveDropped = output<ExchangeMoveDrop>()
  readonly filesDropped = output<ExchangeFilesDrop>()

  /** The drop target of a folder of the breadcrumb ('' = the root), null without a scope or inside an archive. */
  protected targetOf(folderPath: string, archive?: string): ExchangeDropTarget | null {
    const scope = this.scope()
    return scope && !archive ? { scope, folderPath } : null
  }

  protected navigate(path: string, archive?: string): void {
    this.navigated.emit(archive ? { path, archive } : { path })
  }

  protected readonly current = computed(() => this.breadcrumb().at(-1) ?? null)
  protected readonly ancestors = computed(() => this.breadcrumb().slice(0, -1))
  protected readonly parent = computed(() => {
    const segments = this.breadcrumb()
    if (segments.length === 0) return null
    const parent = segments.at(-2)
    return { label: parent?.label ?? 'root', path: parent?.path ?? '', archive: parent?.archive }
  })
}
