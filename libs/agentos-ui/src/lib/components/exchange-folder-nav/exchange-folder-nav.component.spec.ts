import { TestBed } from '@angular/core/testing'
import { ExchangeFileEntryScopeEnum } from '@whoz-oss/agentos-api-client'
import { ExchangeDragService } from '../../services/exchange-drag.service'
import { EXCHANGE_DRAG_TYPE } from '../../services/exchange-drag-drop.utils'
import { ExchangeFolderNavComponent } from './exchange-folder-nav.component'

describe('ExchangeFolderNavComponent', () => {
  function setup(breadcrumb: { label: string; path: string; archive?: string }[]) {
    TestBed.configureTestingModule({ imports: [ExchangeFolderNavComponent] })
    const fixture = TestBed.createComponent(ExchangeFolderNavComponent)
    fixture.componentRef.setInput('breadcrumb', breadcrumb)
    const navigated = jest.fn()
    fixture.componentInstance.navigated.subscribe(navigated)
    fixture.detectChanges()
    return { fixture, navigated, el: fixture.nativeElement as HTMLElement }
  }

  it('offers no Back button at the scope root', () => {
    const { el } = setup([])
    expect(el.querySelector('.folder-nav__back')).toBeNull()
    expect(el.querySelector('[aria-current="location"]')?.textContent?.trim()).toBe('root')
  })

  it('goes back to the scope root from a first-level folder', () => {
    const { el, navigated } = setup([{ label: 'docs', path: 'docs' }])
    const back = el.querySelector<HTMLButtonElement>('.folder-nav__back')!
    expect(back.getAttribute('aria-label')).toBe('Back to root')
    back.click()
    expect(navigated).toHaveBeenCalledWith({ path: '' })
  })

  it('goes back to the parent folder and keeps the current folder as a non-clickable label', () => {
    const { el, navigated } = setup([
      { label: 'docs', path: 'docs' },
      { label: 'api', path: 'docs/api' },
    ])
    const back = el.querySelector<HTMLButtonElement>('.folder-nav__back')!
    expect(back.getAttribute('aria-label')).toBe('Back to docs')
    back.click()
    expect(navigated).toHaveBeenCalledWith({ path: 'docs' })
    const current = el.querySelector('[aria-current="location"]')!
    expect(current.textContent?.trim()).toBe('api')
    expect(current.tagName).not.toBe('BUTTON')
  })

  describe('inside a zip archive', () => {
    const inArchive = [
      { label: 'docs', path: 'docs' },
      { label: 'report.zip', path: '', archive: 'docs/report.zip' },
      { label: 'sub', path: 'sub', archive: 'docs/report.zip' },
    ]

    it('emits the archive with the crumbs that are inside it, and none for the crumbs outside', () => {
      const { el, navigated } = setup(inArchive)
      el.querySelector<HTMLButtonElement>('[data-track="ExchangeFolderNav-ancestor_docs"]')!.click()
      expect(navigated).toHaveBeenLastCalledWith({ path: 'docs' })
      el.querySelector<HTMLButtonElement>('[data-track="ExchangeFolderNav-ancestor_"]')!.click()
      expect(navigated).toHaveBeenLastCalledWith({ path: '', archive: 'docs/report.zip' })
      el.querySelector<HTMLButtonElement>('[data-track="ExchangeFolderNav-root"]')!.click()
      expect(navigated).toHaveBeenLastCalledWith({ path: '' })
    })

    it('goes back to the archive root from a folder of the archive', () => {
      const { el, navigated } = setup(inArchive)
      const back = el.querySelector<HTMLButtonElement>('.folder-nav__back')!
      expect(back.getAttribute('aria-label')).toBe('Back to report.zip')
      back.click()
      expect(navigated).toHaveBeenCalledWith({ path: '', archive: 'docs/report.zip' })
    })

    it('goes back to the folder holding the archive from the archive root', () => {
      const { el, navigated } = setup(inArchive.slice(0, 2))
      el.querySelector<HTMLButtonElement>('.folder-nav__back')!.click()
      expect(navigated).toHaveBeenCalledWith({ path: 'docs' })
    })

    it('goes back to the scope root from an archive at the root', () => {
      const { el, navigated } = setup([{ label: 'a.zip', path: '', archive: 'a.zip' }])
      el.querySelector<HTMLButtonElement>('.folder-nav__back')!.click()
      expect(navigated).toHaveBeenCalledWith({ path: '' })
    })

    it('takes no drop on a crumb or Back that is inside the archive, only outside', () => {
      const { el, fixture } = setup(inArchive)
      fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
      fixture.componentRef.setInput('canWrite', true)
      const moved = jest.fn()
      fixture.componentInstance.moveDropped.subscribe(moved)
      fixture.detectChanges()
      // Dragged from the scope root, so that a move into `docs` is a real move and not a no-op.
      TestBed.inject(ExchangeDragService).source.set({
        scope: ExchangeFileEntryScopeEnum.CASE,
        path: 'a.md',
        directory: false,
      })
      const drop = (element: Element) => {
        const event = new Event('drop', { bubbles: true, cancelable: true })
        Object.defineProperty(event, 'dataTransfer', { value: { types: [EXCHANGE_DRAG_TYPE], files: [] } })
        element.dispatchEvent(event)
      }

      drop(el.querySelector('[data-track="ExchangeFolderNav-ancestor_"]')!)
      drop(el.querySelector('.folder-nav__back')!)
      expect(moved).not.toHaveBeenCalled()

      drop(el.querySelector('[data-track="ExchangeFolderNav-ancestor_docs"]')!)
      expect(moved).toHaveBeenCalledWith(expect.objectContaining({ toDirectory: 'docs' }))
    })
  })

  describe('drops', () => {
    function dropOn(element: Element, types: string[] = [EXCHANGE_DRAG_TYPE]): void {
      const event = new Event('drop', { bubbles: true, cancelable: true })
      Object.defineProperty(event, 'dataTransfer', { value: { types, files: [] } })
      element.dispatchEvent(event)
    }

    function setupDrops(breadcrumb: { label: string; path: string }[]) {
      const context = setup(breadcrumb)
      context.fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
      context.fixture.componentRef.setInput('canWrite', true)
      const moved = jest.fn()
      context.fixture.componentInstance.moveDropped.subscribe(moved)
      context.fixture.detectChanges()
      TestBed.inject(ExchangeDragService).source.set({
        scope: ExchangeFileEntryScopeEnum.CASE,
        path: 'docs/old/deep/a.md',
        directory: false,
      })
      return { ...context, moved }
    }

    const trail = [
      { label: 'docs', path: 'docs' },
      { label: 'old', path: 'docs/old' },
      { label: 'deep', path: 'docs/old/deep' },
    ]

    it('moves an item to the scope root when dropped on the root crumb', () => {
      const { el, moved } = setupDrops(trail)
      dropOn(el.querySelector('[data-track="ExchangeFolderNav-root"]')!)
      expect(moved).toHaveBeenCalledWith({
        source: { scope: 'CASE', path: 'docs/old/deep/a.md', directory: false },
        toDirectory: '',
      })
    })

    it('moves an item to the parent folder when dropped on Back', () => {
      const { el, moved } = setupDrops(trail)
      dropOn(el.querySelector('.folder-nav__back')!)
      expect(moved).toHaveBeenCalledWith(expect.objectContaining({ toDirectory: 'docs/old' }))
    })

    it('moves an item to an ancestor when dropped on its crumb', () => {
      const { el, moved } = setupDrops(trail)
      dropOn(el.querySelector('[data-track="ExchangeFolderNav-ancestor_docs"]')!)
      expect(moved).toHaveBeenCalledWith(expect.objectContaining({ toDirectory: 'docs' }))
    })

    it('does not take a drop on the current folder label', () => {
      const { el, moved } = setupDrops(trail)
      dropOn(el.querySelector('[data-track="ExchangeFolderNav-current"]')!)
      expect(moved).not.toHaveBeenCalled()
    })

    it('takes no drop without a scope', () => {
      const { el, moved, fixture } = setupDrops(trail)
      fixture.componentRef.setInput('scope', null)
      fixture.detectChanges()
      dropOn(el.querySelector('[data-track="ExchangeFolderNav-root"]')!)
      expect(moved).not.toHaveBeenCalled()
    })
  })
})
