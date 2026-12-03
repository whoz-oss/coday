import { Injectable, signal } from '@angular/core'
import {
  dropVerdict,
  EXCHANGE_DRAG_TYPE,
  ExchangeDragSource,
  ExchangeDropTarget,
  ExchangeDropVerdict,
} from './exchange-drag-drop.utils'

/**
 * The drag of an exchange item in progress.
 *
 * A browser hides the content of a drag (`getData`) until the drop: while hovering, a target only sees the types. So
 * the dragged item is held here for the length of the drag, which lets a target refuse a cross-scope or a
 * folder-into-itself move before the drop, with the right cursor.
 */
@Injectable({ providedIn: 'root' })
export class ExchangeDragService {
  readonly source = signal<ExchangeDragSource | null>(null)
  /** Why the target hovered right now refuses the item, or null. */
  readonly refusal = signal<string | null>(null)

  start(source: ExchangeDragSource, event: DragEvent): void {
    this.source.set(source)
    this.refusal.set(null)
    const transfer = event.dataTransfer
    if (!transfer) return
    // Firefox does not start a drag without data. Only the dedicated type is set, never text/plain.
    transfer.setData(EXCHANGE_DRAG_TYPE, JSON.stringify(source))
    transfer.effectAllowed = 'move'
  }

  /** The drag is over. Returns the last refusal seen when it ended on a refused target, then resets. */
  end(): string | null {
    const refusal = this.refusal()
    this.source.set(null)
    this.refusal.set(null)
    return refusal
  }

  /** What dropping the dragged item on [target] does, or null when no item of the drawer is being dragged. */
  verdict(target: ExchangeDropTarget): ExchangeDropVerdict | null {
    const source = this.source()
    return source ? dropVerdict(source, target) : null
  }
}
