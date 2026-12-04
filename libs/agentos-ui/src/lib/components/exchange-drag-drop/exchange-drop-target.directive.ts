import { Directive, inject, input, output, signal } from '@angular/core'
import { ExchangeDragService } from '../../services/exchange-drag.service'
import {
  ExchangeDragSource,
  ExchangeDropTarget,
  isInternalDrag,
  isOsFileDrag,
} from '../../services/exchange-drag-drop.utils'
import { ExchangeScope } from '../../services/exchange-state.service'

export const NO_MOVE_PERMISSION_MESSAGE = 'You do not have permission to move these files.'
export const NO_ADD_PERMISSION_MESSAGE = 'You do not have permission to add files here.'

/** An item of the drawer dropped on a folder. */
export interface ExchangeMoveDrop {
  source: ExchangeDragSource
  /** Destination folder, relative to the scope root ('' = the root). */
  toDirectory: string
}

/** Files of the operating system dropped on a folder. */
export interface ExchangeFilesDrop {
  scope: ExchangeScope
  directory: string
  files: File[]
}

interface Evaluation {
  internal: boolean
  valid: boolean
  /** Shown to the user when the drag ends here. Null: nothing to say (e.g. the item is already in this folder). */
  reason: string | null
}

/**
 * Makes an element a folder that takes drops: an item of the drawer (a move) or files of the operating system (an
 * upload). A `null` target disables it.
 *
 * A drag that is neither (a text selection, for instance) is ignored and left to bubble. On any other drag the events
 * are stopped, so that an enclosing target (the section) does not react while a folder inside it is hovered.
 * Enter/leave pairs are counted instead of reading `relatedTarget`: WebKit reports it as null on dragleave.
 * An invalid target does not cancel `dragover`, so the browser shows the no-drop cursor and never drops.
 */
@Directive({
  selector: '[agentosExchangeDropTarget]',
  standalone: true,
  host: {
    '[class.exchange-drop--over]': 'state() === "over"',
    '[class.exchange-drop--invalid]': 'state() === "invalid"',
    '(dragenter)': 'onDragEnter($event)',
    '(dragover)': 'onDragOver($event)',
    '(dragleave)': 'onDragLeave($event)',
    '(drop)': 'onDrop($event)',
  },
})
export class ExchangeDropTargetDirective {
  readonly target = input<ExchangeDropTarget | null>(null, { alias: 'agentosExchangeDropTarget' })
  /** Whether files of the operating system are accepted here. */
  readonly acceptFiles = input(true)
  readonly canWrite = input(false)

  readonly moveDropped = output<ExchangeMoveDrop>()
  readonly filesDropped = output<ExchangeFilesDrop>()

  protected readonly state = signal<'idle' | 'over' | 'invalid'>('idle')

  private readonly drag = inject(ExchangeDragService)
  private depth = 0

  protected onDragEnter(event: DragEvent): void {
    const evaluation = this.evaluate(event)
    if (!evaluation) return
    event.stopPropagation()
    this.depth++
    this.apply(event, evaluation)
  }

  protected onDragOver(event: DragEvent): void {
    const evaluation = this.evaluate(event)
    if (!evaluation) return
    event.stopPropagation()
    this.apply(event, evaluation)
  }

  protected onDragLeave(event: DragEvent): void {
    if (!this.evaluate(event)) return
    event.stopPropagation()
    if (this.depth > 0) this.depth--
    if (this.depth === 0) {
      this.state.set('idle')
      this.drag.refusal.set(null)
    }
  }

  protected onDrop(event: DragEvent): void {
    const evaluation = this.evaluate(event)
    if (!evaluation) return
    event.stopPropagation()
    this.depth = 0
    this.state.set('idle')
    if (!evaluation.valid) {
      // Only a valid target cancelled dragover, so the browser does not normally drop here. If it does, files must not
      // be opened by the browser.
      if (!evaluation.internal) event.preventDefault()
      return
    }
    event.preventDefault()
    const target = this.target()
    if (!target) return
    if (evaluation.internal) {
      const source = this.drag.source()
      // The drag is over: its source (the row) may be gone before its own dragend.
      this.drag.end()
      if (source) this.moveDropped.emit({ source, toDirectory: target.folderPath })
    } else {
      const files = Array.from(event.dataTransfer?.files ?? [])
      if (files.length > 0) this.filesDropped.emit({ scope: target.scope, directory: target.folderPath, files })
    }
  }

  private apply(event: DragEvent, evaluation: Evaluation): void {
    if (evaluation.valid) {
      event.preventDefault()
      if (event.dataTransfer) event.dataTransfer.dropEffect = evaluation.internal ? 'move' : 'copy'
      this.state.set('over')
      if (evaluation.internal) this.drag.refusal.set(null)
    } else {
      if (event.dataTransfer) event.dataTransfer.dropEffect = 'none'
      this.state.set(evaluation.reason ? 'invalid' : 'idle')
      if (evaluation.internal) this.drag.refusal.set(evaluation.reason)
    }
  }

  /** What this target makes of the drag, or null when the drag is none of its business. */
  private evaluate(event: DragEvent): Evaluation | null {
    const target = this.target()
    if (!target) return null
    const types = event.dataTransfer?.types
    if (isInternalDrag(types)) {
      if (!this.canWrite()) return { internal: true, valid: false, reason: NO_MOVE_PERMISSION_MESSAGE }
      const verdict = this.drag.verdict(target)
      // The drag started elsewhere (another window): nothing is known about it.
      if (!verdict) return { internal: true, valid: false, reason: null }
      if (verdict.kind === 'refused') return { internal: true, valid: false, reason: verdict.reason }
      if (verdict.kind === 'noop') return { internal: true, valid: false, reason: null }
      return { internal: true, valid: true, reason: null }
    }
    if (isOsFileDrag(types)) {
      const valid = this.acceptFiles() && this.canWrite()
      return { internal: false, valid, reason: valid ? null : NO_ADD_PERMISSION_MESSAGE }
    }
    return null
  }
}
