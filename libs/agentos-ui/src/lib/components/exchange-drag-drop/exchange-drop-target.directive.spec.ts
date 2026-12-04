import { ChangeDetectionStrategy, Component } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ExchangeFileEntryScopeEnum } from '@whoz-oss/agentos-api-client'
import { ExchangeDragService } from '../../services/exchange-drag.service'
import { EXCHANGE_DRAG_TYPE, ExchangeDragSource, ExchangeDropTarget } from '../../services/exchange-drag-drop.utils'
import { ExchangeDropTargetDirective, ExchangeFilesDrop, ExchangeMoveDrop } from './exchange-drop-target.directive'

const CASE = ExchangeFileEntryScopeEnum.CASE
const NAMESPACE = ExchangeFileEntryScopeEnum.NAMESPACE

@Component({
  standalone: true,
  changeDetection: ChangeDetectionStrategy.Default,
  imports: [ExchangeDropTargetDirective],
  template: `
    <div
      id="target"
      [agentosExchangeDropTarget]="target"
      [canWrite]="canWrite"
      [acceptFiles]="acceptFiles"
      (moveDropped)="moves.push($event)"
      (filesDropped)="uploads.push($event)"
    >
      <span id="child">child</span>
    </div>
  `,
})
class HostComponent {
  target: ExchangeDropTarget | null = { scope: CASE, folderPath: 'docs' }
  canWrite = true
  acceptFiles = true
  moves: ExchangeMoveDrop[] = []
  uploads: ExchangeFilesDrop[] = []
}

interface FakeDrag {
  event: DragEvent
  transfer: { types: string[]; files: File[]; dropEffect: string }
  preventDefault: jest.SpyInstance
  stopPropagation: jest.SpyInstance
}

function dragEvent(type: string, types: string[], files: File[] = []): FakeDrag {
  const transfer = { types, files, dropEffect: 'none' }
  const event = new Event(type, { bubbles: true, cancelable: true }) as unknown as DragEvent
  Object.defineProperty(event, 'dataTransfer', { value: transfer })
  return {
    event,
    transfer,
    preventDefault: jest.spyOn(event, 'preventDefault'),
    stopPropagation: jest.spyOn(event, 'stopPropagation'),
  }
}

describe('ExchangeDropTargetDirective', () => {
  let fixture: ComponentFixture<HostComponent>
  let host: HostComponent
  let element: HTMLElement
  let drag: ExchangeDragService

  function startDrag(source: ExchangeDragSource): void {
    drag.source.set(source)
  }

  beforeEach(() => {
    fixture = TestBed.createComponent(HostComponent)
    host = fixture.componentInstance
    drag = TestBed.inject(ExchangeDragService)
    fixture.detectChanges()
    element = fixture.nativeElement.querySelector('#target')
  })

  describe('an item of the drawer', () => {
    it('accepts a valid move: cancels dragover, highlights, then emits the move on drop', () => {
      startDrag({ scope: CASE, path: 'a.md', directory: false })

      const over = dragEvent('dragover', [EXCHANGE_DRAG_TYPE])
      element.dispatchEvent(over.event)
      fixture.detectChanges()
      expect(over.preventDefault).toHaveBeenCalled()
      expect(over.transfer.dropEffect).toBe('move')
      expect(element.classList).toContain('exchange-drop--over')

      const drop = dragEvent('drop', [EXCHANGE_DRAG_TYPE])
      element.dispatchEvent(drop.event)
      fixture.detectChanges()
      expect(host.moves).toEqual([{ source: { scope: CASE, path: 'a.md', directory: false }, toDirectory: 'docs' }])
      expect(element.classList).not.toContain('exchange-drop--over')
      expect(drag.source()).toBeNull()
    })

    it('refuses a move between scopes: no preventDefault, invalid style, reason kept', () => {
      startDrag({ scope: NAMESPACE, path: 'a.md', directory: false })

      const over = dragEvent('dragover', [EXCHANGE_DRAG_TYPE])
      element.dispatchEvent(over.event)
      fixture.detectChanges()

      expect(over.preventDefault).not.toHaveBeenCalled()
      expect(element.classList).toContain('exchange-drop--invalid')
      expect(drag.refusal()).toBe('Files cannot be moved between case files and namespace files.')
    })

    it('refuses a folder dragged onto its descendant', () => {
      startDrag({ scope: CASE, path: 'docs', directory: true })
      host.target = { scope: CASE, folderPath: 'docs/old' }
      fixture.detectChanges()

      const over = dragEvent('dragover', [EXCHANGE_DRAG_TYPE])
      element.dispatchEvent(over.event)

      expect(over.preventDefault).not.toHaveBeenCalled()
      expect(drag.refusal()).toBe('A folder cannot be moved into itself.')
    })

    it('does nothing, silently, for an item already in the folder', () => {
      startDrag({ scope: CASE, path: 'docs/a.md', directory: false })

      const over = dragEvent('dragover', [EXCHANGE_DRAG_TYPE])
      element.dispatchEvent(over.event)
      fixture.detectChanges()

      expect(over.preventDefault).not.toHaveBeenCalled()
      expect(element.classList).not.toContain('exchange-drop--invalid')
      expect(element.classList).not.toContain('exchange-drop--over')
      expect(drag.refusal()).toBeNull()
    })

    it('refuses without the write permission', () => {
      startDrag({ scope: CASE, path: 'a.md', directory: false })
      host.canWrite = false
      fixture.detectChanges()

      const over = dragEvent('dragover', [EXCHANGE_DRAG_TYPE])
      element.dispatchEvent(over.event)

      expect(over.preventDefault).not.toHaveBeenCalled()
      expect(drag.refusal()).toBe('You do not have permission to move these files.')
    })

    it('keeps the highlight while crossing a child, and clears it on the real exit', () => {
      startDrag({ scope: CASE, path: 'a.md', directory: false })
      const child = fixture.nativeElement.querySelector('#child') as HTMLElement

      element.dispatchEvent(dragEvent('dragenter', [EXCHANGE_DRAG_TYPE]).event)
      child.dispatchEvent(dragEvent('dragenter', [EXCHANGE_DRAG_TYPE]).event)
      element.dispatchEvent(dragEvent('dragleave', [EXCHANGE_DRAG_TYPE]).event)
      fixture.detectChanges()
      expect(element.classList).toContain('exchange-drop--over')

      child.dispatchEvent(dragEvent('dragleave', [EXCHANGE_DRAG_TYPE]).event)
      fixture.detectChanges()
      expect(element.classList).not.toContain('exchange-drop--over')
    })

    it('stops the events so an enclosing target does not react', () => {
      startDrag({ scope: CASE, path: 'a.md', directory: false })
      const over = dragEvent('dragover', [EXCHANGE_DRAG_TYPE])
      element.dispatchEvent(over.event)
      expect(over.stopPropagation).toHaveBeenCalled()
    })
  })

  describe('files of the operating system', () => {
    it('uploads dropped files to the folder', () => {
      const file = new File(['x'], 'x.txt')

      const over = dragEvent('dragover', ['Files'])
      element.dispatchEvent(over.event)
      expect(over.preventDefault).toHaveBeenCalled()
      expect(over.transfer.dropEffect).toBe('copy')

      element.dispatchEvent(dragEvent('drop', ['Files'], [file]).event)

      expect(host.uploads).toEqual([{ scope: CASE, directory: 'docs', files: [file] }])
    })

    it('refuses them without the write permission, and does not emit', () => {
      host.canWrite = false
      fixture.detectChanges()

      const over = dragEvent('dragover', ['Files'])
      element.dispatchEvent(over.event)
      expect(over.preventDefault).not.toHaveBeenCalled()

      element.dispatchEvent(dragEvent('drop', ['Files'], [new File(['x'], 'x.txt')]).event)
      expect(host.uploads).toEqual([])
    })

    it('refuses them where files are not accepted', () => {
      host.acceptFiles = false
      fixture.detectChanges()

      const over = dragEvent('dragover', ['Files'])
      element.dispatchEvent(over.event)

      expect(over.preventDefault).not.toHaveBeenCalled()
    })
  })

  describe('what is none of its business', () => {
    it('ignores a text drag and lets it bubble', () => {
      const over = dragEvent('dragover', ['text/plain'])
      element.dispatchEvent(over.event)

      expect(over.preventDefault).not.toHaveBeenCalled()
      expect(over.stopPropagation).not.toHaveBeenCalled()
    })

    it('ignores everything with a null target', () => {
      host.target = null
      fixture.detectChanges()
      startDrag({ scope: CASE, path: 'a.md', directory: false })

      const over = dragEvent('dragover', [EXCHANGE_DRAG_TYPE])
      element.dispatchEvent(over.event)
      const files = dragEvent('dragover', ['Files'])
      element.dispatchEvent(files.event)

      expect(over.preventDefault).not.toHaveBeenCalled()
      expect(files.preventDefault).not.toHaveBeenCalled()
      expect(over.stopPropagation).not.toHaveBeenCalled()
    })
  })
})
