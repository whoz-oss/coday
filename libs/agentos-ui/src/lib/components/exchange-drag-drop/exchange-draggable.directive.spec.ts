import { ChangeDetectionStrategy, Component } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ExchangeFileEntryScopeEnum } from '@whoz-oss/agentos-api-client'
import { ExchangeDragService } from '../../services/exchange-drag.service'
import { EXCHANGE_DRAG_TYPE, ExchangeDragSource } from '../../services/exchange-drag-drop.utils'
import { ExchangeDraggableDirective } from './exchange-draggable.directive'

@Component({
  standalone: true,
  changeDetection: ChangeDetectionStrategy.Default,
  imports: [ExchangeDraggableDirective],
  template: `<div id="row" [agentosExchangeDraggable]="source" (dragRefused)="refused.push($event)">row</div>`,
})
class HostComponent {
  source: ExchangeDragSource | null = { scope: ExchangeFileEntryScopeEnum.CASE, path: 'docs/a.md', directory: false }
  refused: string[] = []
}

function dragEvent(type: string, dropEffect = 'none'): { event: DragEvent; transfer: Record<string, unknown> } {
  const transfer = { setData: jest.fn(), effectAllowed: 'uninitialized', dropEffect, types: [] as string[] }
  const event = new Event(type, { bubbles: true, cancelable: true }) as unknown as DragEvent
  Object.defineProperty(event, 'dataTransfer', { value: transfer })
  return { event, transfer }
}

describe('ExchangeDraggableDirective', () => {
  let fixture: ComponentFixture<HostComponent>
  let host: HostComponent
  let element: HTMLElement
  let drag: ExchangeDragService

  beforeEach(() => {
    fixture = TestBed.createComponent(HostComponent)
    host = fixture.componentInstance
    drag = TestBed.inject(ExchangeDragService)
    fixture.detectChanges()
    element = fixture.nativeElement.querySelector('#row')
  })

  it('is draggable only with a source', () => {
    expect(element.getAttribute('draggable')).toBe('true')
    host.source = null
    fixture.detectChanges()
    expect(element.hasAttribute('draggable')).toBe(false)
  })

  it('starts a drag with the exchange type only, never text', () => {
    const { event, transfer } = dragEvent('dragstart')
    element.dispatchEvent(event)

    expect(transfer['setData']).toHaveBeenCalledTimes(1)
    expect(transfer['setData']).toHaveBeenCalledWith(
      EXCHANGE_DRAG_TYPE,
      JSON.stringify({ scope: 'CASE', path: 'docs/a.md', directory: false })
    )
    expect(transfer['setData']).not.toHaveBeenCalledWith('text/plain', expect.anything())
    expect(transfer['effectAllowed']).toBe('move')
    expect(drag.source()).toEqual({ scope: 'CASE', path: 'docs/a.md', directory: false })
  })

  it('does not start a drag without a source', () => {
    host.source = null
    fixture.detectChanges()
    const { event, transfer } = dragEvent('dragstart')
    element.dispatchEvent(event)

    expect(transfer['setData']).not.toHaveBeenCalled()
    expect(drag.source()).toBeNull()
  })

  it('reports the refusal when the drag ends on a target that refused it', () => {
    element.dispatchEvent(dragEvent('dragstart').event)
    drag.refusal.set('A folder cannot be moved into itself.')

    element.dispatchEvent(dragEvent('dragend', 'none').event)

    expect(host.refused).toEqual(['A folder cannot be moved into itself.'])
    expect(drag.source()).toBeNull()
    expect(drag.refusal()).toBeNull()
  })

  it('says nothing when the drag ended on a drop', () => {
    element.dispatchEvent(dragEvent('dragstart').event)
    drag.refusal.set('refused')

    element.dispatchEvent(dragEvent('dragend', 'move').event)

    expect(host.refused).toEqual([])
  })
})
