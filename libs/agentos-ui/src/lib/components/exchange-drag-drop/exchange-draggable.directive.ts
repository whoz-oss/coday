import { Directive, inject, input, output } from '@angular/core'
import { ExchangeDragService } from '../../services/exchange-drag.service'
import { ExchangeDragSource } from '../../services/exchange-drag-drop.utils'

/**
 * Makes an element the handle of a drag of an exchange item. A `null` source disables it (no `draggable` attribute).
 *
 * The drag carries only the dedicated exchange type (see [ExchangeDragService.start]), never text, so dropping it on
 * the chat composer inserts and attaches nothing.
 */
@Directive({
  selector: '[agentosExchangeDraggable]',
  standalone: true,
  host: {
    '[attr.draggable]': 'source() ? "true" : null',
    '(dragstart)': 'onDragStart($event)',
    '(dragend)': 'onDragEnd($event)',
  },
})
export class ExchangeDraggableDirective {
  readonly source = input<ExchangeDragSource | null>(null, { alias: 'agentosExchangeDraggable' })
  /** The drag ended on a target that refused the item: the reason to show. */
  readonly dragRefused = output<string>()

  private readonly drag = inject(ExchangeDragService)

  protected onDragStart(event: DragEvent): void {
    const source = this.source()
    if (!source) return
    // A drag of a nested draggable (a file row in a folder row) must not start the outer one.
    event.stopPropagation()
    this.drag.start(source, event)
  }

  protected onDragEnd(event: DragEvent): void {
    if (!this.source()) return
    event.stopPropagation()
    const refusal = this.drag.end()
    if (refusal && event.dataTransfer?.dropEffect === 'none') this.dragRefused.emit(refusal)
  }
}
