import { fakeAsync, flush, TestBed, tick } from '@angular/core/testing'
import { By } from '@angular/platform-browser'
import { BehaviorSubject, of, Subject } from 'rxjs'
import { MatDialog } from '@angular/material/dialog'
import { ExchangeEnvironmentService, ExchangeEnvironment } from '../../services/exchange-environment.service'
import { CaseWorkspaceService } from '../../services/case-workspace.service'
import { ExchangeFileEntryScopeEnum, PROJECT_SCOPE } from '@whoz-oss/agentos-api-client'
import { ExchangeDragService } from '../../services/exchange-drag.service'
import { EXCHANGE_DRAG_TYPE } from '../../services/exchange-drag-drop.utils'
import { ExchangeDrawerComponent } from './exchange-drawer.component'
import { ExchangeContentViewerComponent } from '../exchange-content-viewer/exchange-content-viewer.component'
import { ExchangeFileListComponent } from '../exchange-file-list/exchange-file-list.component'

describe('ExchangeDrawerComponent page mode', () => {
  const NS = ExchangeFileEntryScopeEnum.NAMESPACE
  const entry = (path: string) => ({ path, name: path.split('/').pop() as string, directory: false, size: 1 })

  function setup(mode?: 'page') {
    TestBed.configureTestingModule({ imports: [ExchangeDrawerComponent] })
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    if (mode) fixture.componentRef.setInput('mode', mode)
    fixture.componentRef.setInput('caseStatus', 'ready')
    fixture.componentRef.setInput('caseSectionVisible', true)
    fixture.componentRef.setInput('caseFiles', [entry('notes.md')])
    fixture.componentRef.setInput('namespaceStatus', 'ready')
    fixture.componentRef.setInput('namespaceSectionVisible', true)
    fixture.componentRef.setInput('namespaceFiles', [entry('readme.md')])
    fixture.componentRef.setInput('contentStatus', 'ready')
    fixture.componentRef.setInput('selectedContent', 'hello')
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const open = (path = 'readme.md') => {
      fixture.componentRef.setInput('activeFile', { scope: NS, path })
      fixture.detectChanges()
    }
    return { fixture, el, open }
  }

  it('has no header and no case section, even when the case section is visible, but keeps the namespace one', () => {
    const { el } = setup('page')
    expect(el.querySelector('.ds-side-panel__header')).toBeNull()
    expect(el.querySelector('[data-track="ExchangeDrawer-caseSection"]')).toBeNull()
    expect(el.querySelector('[data-track="ExchangeDrawer-namespaceSection"]')).not.toBeNull()
    expect(el.querySelector('.exchange-drawer--page')).not.toBeNull()
  })

  it('says no files are available when the namespace section is hidden, whatever the case section', () => {
    const { fixture, el } = setup('page')
    fixture.componentRef.setInput('namespaceSectionVisible', false)
    fixture.detectChanges()
    expect(el.textContent).toContain('No files available.')
  })

  it('shows a placeholder in the viewer pane until a file is open', () => {
    const { fixture, el } = setup('page')
    expect(el.querySelector('agentos-exchange-content-viewer')).toBeNull()
    expect(el.querySelector('.exchange-drawer__pane--viewer')?.textContent).toContain('Select a file to preview it')
    expect(fixture.debugElement.query(By.directive(ExchangeFileListComponent))).not.toBeNull()
  })

  it('shows the list and the viewer side by side when a file is open', () => {
    const { fixture, el, open } = setup('page')
    open()
    expect(fixture.debugElement.query(By.directive(ExchangeFileListComponent))).not.toBeNull()
    expect(fixture.debugElement.query(By.directive(ExchangeContentViewerComponent))).not.toBeNull()
    expect(el.querySelector('.exchange-drawer__pane--list agentos-exchange-file-list')).not.toBeNull()
    expect(el.querySelector('.exchange-drawer__pane--viewer agentos-exchange-content-viewer')).not.toBeNull()
    expect(el.querySelector('.exchange-drawer__pane--viewer')?.textContent).not.toContain('Select a file to preview it')
  })

  it('does not offer the selection composer in the viewer', () => {
    const { fixture, open } = setup('page')
    open()
    const viewer = fixture.debugElement.query(By.directive(ExchangeContentViewerComponent))
    expect(viewer.componentInstance.selectionActions()).toBe(false)
  })

  it('closes the viewer pane through the back button, the list staying in place', () => {
    const { fixture, el, open } = setup('page')
    const closed = jest.fn()
    fixture.componentInstance.viewerClosed.subscribe(closed)
    open()
    el.querySelector<HTMLButtonElement>('.exchange-content-viewer__header button[title="Back to files"]')!.click()
    expect(closed).toHaveBeenCalled()
  })

  describe('drawer mode (default)', () => {
    it('keeps the header and both sections', () => {
      const { el } = setup()
      expect(el.querySelector('.ds-side-panel__header')).not.toBeNull()
      expect(el.querySelector('[data-track="ExchangeDrawer-caseSection"]')).not.toBeNull()
      expect(el.querySelector('[data-track="ExchangeDrawer-namespaceSection"]')).not.toBeNull()
      expect(el.querySelector('.exchange-drawer__split')).toBeNull()
    })

    it('swaps the lists for the viewer, which offers the selection composer', () => {
      const { fixture, el, open } = setup()
      open()
      expect(fixture.debugElement.query(By.directive(ExchangeFileListComponent))).toBeNull()
      expect(el.querySelector('.ds-side-panel__header')).toBeNull()
      const viewer = fixture.debugElement.query(By.directive(ExchangeContentViewerComponent))
      expect(viewer.componentInstance.selectionActions()).toBe(true)
    })
  })
})

describe('ExchangeDrawerComponent namespace filter', () => {
  const manifestFile = (path: string) => ({
    path,
    filename: path.split('/').pop() as string,
    size: 10,
    lastModified: '2026-01-01T00:00:00Z',
    scope: ExchangeFileEntryScopeEnum.NAMESPACE,
  })
  const manifest = ['README.md', 'docs/api/guide.md', 'docs/api/spec.yaml', 'notes/todo.txt'].map(manifestFile)

  function setup() {
    TestBed.configureTestingModule({ imports: [ExchangeDrawerComponent] })
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    fixture.componentRef.setInput('namespaceStatus', 'ready')
    fixture.componentRef.setInput('namespaceSectionVisible', true)
    fixture.componentRef.setInput('caseStatus', 'ready')
    fixture.componentRef.setInput('namespaceFiles', [
      { path: 'README.md', name: 'README.md', directory: false, size: 10 },
    ])
    fixture.componentRef.setInput('namespaceFolders', [{ path: 'docs', name: 'docs', directory: true }])
    const changed = jest.fn()
    const folderOpened = jest.fn()
    const fileSelected = jest.fn()
    fixture.componentInstance.filterChanged.subscribe(({ scope, query }) => {
      if (scope === ExchangeFileEntryScopeEnum.NAMESPACE) changed(query)
    })
    fixture.componentInstance.folderOpened.subscribe(folderOpened)
    fixture.componentInstance.fileSelected.subscribe(fileSelected)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const type = (value: string) => {
      const input = el.querySelector<HTMLInputElement>('input[type="search"]')!
      input.value = value
      input.dispatchEvent(new Event('input'))
      tick(150)
      fixture.detectChanges()
    }
    return { fixture, el, changed, folderOpened, fileSelected, type }
  }
  const text = (el: HTMLElement) => el.textContent?.replace(/\s+/g, ' ') ?? ''

  it('offers a filter field with a label once the section has content', () => {
    const { el } = setup()
    const input = el.querySelector<HTMLInputElement>('input[type="search"]')!
    expect(input.placeholder).toBe('Filter files…')
    expect(input.getAttribute('aria-label')).toBeTruthy()
  })

  it('hides the filter on an empty namespace and shows it when the listing gains a file', () => {
    TestBed.configureTestingModule({ imports: [ExchangeDrawerComponent] })
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    fixture.componentRef.setInput('namespaceStatus', 'ready')
    fixture.componentRef.setInput('namespaceSectionVisible', true)
    fixture.componentRef.setInput('caseStatus', 'ready')
    fixture.detectChanges()
    expect(fixture.nativeElement.querySelector('input[type="search"]')).toBeNull()
    fixture.componentRef.setInput('namespaceFiles', [{ path: 'new.txt', name: 'new.txt', directory: false }])
    fixture.detectChanges()
    expect(
      fixture.nativeElement.querySelector('input[aria-label="Filter namespace files by name or path"]')
    ).not.toBeNull()
    fixture.componentRef.setInput('namespaceFiles', [])
    fixture.detectChanges()
    expect(fixture.nativeElement.querySelector('input[type="search"]')).toBeNull()
    fixture.destroy()
  })

  it('keeps an active namespace filter usable if the listing becomes empty, then hides it on clear', fakeAsync(() => {
    const { fixture, el, changed, type } = setup()
    document.body.appendChild(el)
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    fixture.componentRef.setInput('namespaceManifest', manifest)
    type('guide')
    fixture.componentRef.setInput('namespaceFiles', [])
    fixture.componentRef.setInput('namespaceFolders', [])
    fixture.componentRef.setInput('namespaceManifest', [])
    fixture.detectChanges()
    expect(el.querySelector<HTMLInputElement>('input[type="search"]')?.value).toBe('guide')
    expect(text(el)).toContain('No files match')
    el.querySelector<HTMLButtonElement>('.exchange-drawer__filter-clear')!.click()
    fixture.detectChanges()
    expect(changed).toHaveBeenLastCalledWith('')
    expect(el.querySelector('input[type="search"]')).toBeNull()
    expect(document.activeElement).toBe(el.querySelector('.ds-panel-section__title'))
    expect(text(el)).toContain('No namespace files')
    fixture.destroy()
    el.remove()
  }))

  it('shows the namespace filter for a folder or a breadcrumb even with no current files', () => {
    const { fixture, el } = setup()
    fixture.componentRef.setInput('namespaceFiles', [])
    fixture.detectChanges()
    expect(el.querySelector('input[type="search"]')).not.toBeNull()
    fixture.componentRef.setInput('namespaceFolders', [])
    fixture.componentRef.setInput('namespaceBreadcrumb', [{ label: 'docs', path: 'docs' }])
    fixture.detectChanges()
    expect(el.querySelector('input[type="search"]')).not.toBeNull()
    fixture.destroy()
  })

  it('debounces the query, then hides the browse view behind a spinner until the manifest arrives', fakeAsync(() => {
    const { fixture, el, changed } = setup()
    const input = el.querySelector<HTMLInputElement>('input[type="search"]')!
    input.value = 'gu'
    input.dispatchEvent(new Event('input'))
    tick(100)
    expect(changed).not.toHaveBeenCalled()
    tick(60)
    fixture.componentRef.setInput('namespaceManifestStatus', 'loading')
    fixture.detectChanges()
    expect(changed).toHaveBeenCalledWith('gu')
    expect(el.querySelector('ds-spinner')).not.toBeNull()
    expect(el.querySelector('agentos-exchange-file-list')).toBeNull()
    expect(el.querySelector('agentos-exchange-folder-nav')).toBeNull()
  }))

  it('shows matching files with their ancestor folders, indented', fakeAsync(() => {
    const { fixture, el, type } = setup()
    fixture.componentRef.setInput('namespaceManifest', manifest)
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    type('guide')
    const rows = Array.from(el.querySelectorAll('.exchange-drawer__tree > li'))
    expect(rows).toHaveLength(3)
    expect(rows[0]!.textContent).toContain('docs')
    expect(rows[1]!.textContent).toContain('api')
    expect(rows[2]!.querySelector('agentos-exchange-item')?.textContent).toContain('guide.md')
    expect((rows[2] as HTMLElement).style.paddingLeft).toBe('1.75rem')
    expect(el.querySelector('agentos-exchange-file-list')).toBeNull()
  }))

  it('previews, downloads and deletes a filtered file with its full path', fakeAsync(() => {
    const { fixture, el, fileSelected, type } = setup()
    fixture.componentRef.setInput('canWriteNamespace', true)
    fixture.componentRef.setInput('namespaceManifest', manifest)
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    const download = jest.fn()
    const remove = jest.fn()
    fixture.componentInstance.downloadRequested.subscribe(download)
    fixture.componentInstance.deleteRequested.subscribe(remove)
    type('spec')
    el.querySelector<HTMLButtonElement>('agentos-exchange-item .exchange-item__main')!.click()
    expect(fileSelected).toHaveBeenCalledWith({
      scope: ExchangeFileEntryScopeEnum.NAMESPACE,
      path: 'docs/api/spec.yaml',
    })
    const chooseItem = (action: string) => {
      el.querySelector<HTMLButtonElement>('[data-track="ExchangeItem-menu_NAMESPACE:docs/api/spec.yaml"]')!.click()
      fixture.detectChanges()
      document
        .querySelector<HTMLButtonElement>(`[data-track="ExchangeItem-${action}_NAMESPACE:docs/api/spec.yaml"]`)!
        .click()
      fixture.detectChanges()
    }
    chooseItem('download')
    expect(download).toHaveBeenCalledWith({ scope: ExchangeFileEntryScopeEnum.NAMESPACE, path: 'docs/api/spec.yaml' })
    chooseItem('delete')
    expect(remove).toHaveBeenCalledWith({ scope: ExchangeFileEntryScopeEnum.NAMESPACE, path: 'docs/api/spec.yaml' })
    // the menu items of a filtered row carry no rename or move
    el.querySelector<HTMLButtonElement>('[data-track="ExchangeItem-menu_NAMESPACE:docs/api/spec.yaml"]')!.click()
    fixture.detectChanges()
    expect(document.querySelector('[data-track^="ExchangeItem-rename_"]')).toBeNull()
    expect(document.querySelector('[data-track^="ExchangeItem-move_"]')).toBeNull()
    flush()
  }))

  it('offers copy relative path on filtered rows, copying the full path', fakeAsync(() => {
    const writeText = jest.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
    const { fixture, el, type } = setup()
    fixture.componentRef.setInput('namespaceManifest', manifest)
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    type('spec')
    el.querySelector<HTMLButtonElement>('[data-track="ExchangeItem-menu_NAMESPACE:docs/api/spec.yaml"]')!.click()
    fixture.detectChanges()
    document
      .querySelector<HTMLButtonElement>('[data-track="ExchangeItem-copyPath_NAMESPACE:docs/api/spec.yaml"]')!
      .click()
    tick(0)
    expect(writeText).toHaveBeenCalledWith('docs/api/spec.yaml')
    tick(1500)
    flush()
    Object.defineProperty(navigator, 'clipboard', { value: undefined, configurable: true })
  }))

  it('says so when no file matches', fakeAsync(() => {
    const { fixture, el, type } = setup()
    fixture.componentRef.setInput('namespaceManifest', manifest)
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    type('zzz')
    expect(text(el)).toContain('No files match "zzz"')
    expect(el.querySelector('.exchange-drawer__tree')).toBeNull()
  }))

  it('reports a manifest failure with a retry', fakeAsync(() => {
    const { fixture, el, type } = setup()
    fixture.componentRef.setInput('namespaceManifestStatus', 'error')
    const retry = jest.fn()
    fixture.componentInstance.filterRetry.subscribe(retry)
    type('x')
    expect(el.querySelector('[role="alert"]')?.textContent).toContain("Couldn't search namespace files")
    el.querySelector<HTMLButtonElement>('[role="alert"] button')!.click()
    expect(retry).toHaveBeenCalledWith(ExchangeFileEntryScopeEnum.NAMESPACE)
  }))

  it('hints when the matches were cut', fakeAsync(() => {
    const { fixture, el, type } = setup()
    const many = Array.from({ length: 520 }, (_, i) => manifestFile(`bulk/file-${i}.txt`))
    fixture.componentRef.setInput('namespaceManifest', many)
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    type('file-')
    expect(text(el)).toContain('Showing first 500 matches')
    expect(el.querySelectorAll('agentos-exchange-item')).toHaveLength(500)
  }))

  it('clears through the button and restores the browse view untouched', fakeAsync(() => {
    const { fixture, el, changed, folderOpened, type } = setup()
    fixture.componentRef.setInput('namespaceManifest', manifest)
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    type('guide')
    expect(el.querySelector('agentos-exchange-file-list')).toBeNull()
    el.querySelector<HTMLButtonElement>('.exchange-drawer__filter-clear')!.click()
    fixture.detectChanges()
    expect(changed).toHaveBeenLastCalledWith('')
    expect(el.querySelector<HTMLInputElement>('input[type="search"]')!.value).toBe('')
    expect(el.querySelector('agentos-exchange-file-list')).not.toBeNull()
    expect(el.querySelector('agentos-exchange-folder-nav')).not.toBeNull()
    expect(el.querySelector('.exchange-drawer__tree')).toBeNull()
    expect(folderOpened).not.toHaveBeenCalled()
  }))

  it('clears on Escape without letting the key reach the panel', fakeAsync(() => {
    const { fixture, el, changed, type } = setup()
    fixture.componentRef.setInput('namespaceManifest', manifest)
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    type('guide')
    const event = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })
    const stop = jest.spyOn(event, 'stopPropagation')
    el.querySelector('input[type="search"]')!.dispatchEvent(event)
    fixture.detectChanges()
    expect(stop).toHaveBeenCalled()
    expect(changed).toHaveBeenLastCalledWith('')
    expect(el.querySelector('agentos-exchange-file-list')).not.toBeNull()
  }))

  it('opening a folder of the tree clears the filter and browses into it', fakeAsync(() => {
    const { fixture, el, changed, folderOpened, type } = setup()
    fixture.componentRef.setInput('namespaceManifest', manifest)
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    type('guide')
    el.querySelector<HTMLButtonElement>('.exchange-drawer__tree .exchange-drawer__folder')!.click()
    fixture.detectChanges()
    expect(folderOpened).toHaveBeenCalledWith({ scope: ExchangeFileEntryScopeEnum.NAMESPACE, path: 'docs' })
    expect(changed).toHaveBeenLastCalledWith('')
    expect(el.querySelector('agentos-exchange-file-list')).not.toBeNull()
  }))

  it('keeps the query when the viewer opens and closes', fakeAsync(() => {
    const { fixture, el, type } = setup()
    fixture.componentRef.setInput('namespaceManifest', manifest)
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    type('guide')
    fixture.componentRef.setInput('activeFile', {
      scope: ExchangeFileEntryScopeEnum.NAMESPACE,
      path: 'docs/api/guide.md',
    })
    fixture.detectChanges()
    expect(el.querySelector('input[type="search"]')).toBeNull()
    fixture.componentRef.setInput('activeFile', null)
    fixture.detectChanges()
    expect(el.querySelector<HTMLInputElement>('input[type="search"]')!.value).toBe('guide')
    expect(el.querySelectorAll('.exchange-drawer__tree > li')).toHaveLength(3)
  }))
})

describe('ExchangeDrawerComponent referenced files', () => {
  const NS = ExchangeFileEntryScopeEnum.NAMESPACE
  const CASE = ExchangeFileEntryScopeEnum.CASE
  const entry = (path: string) => ({ path, name: path.split('/').pop() as string, directory: false, size: 1 })

  function setup(selectable = true) {
    TestBed.configureTestingModule({ imports: [ExchangeDrawerComponent] })
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    fixture.componentRef.setInput('caseStatus', 'ready')
    fixture.componentRef.setInput('caseSectionVisible', true)
    fixture.componentRef.setInput('caseFiles', [entry('notes/todo.md')])
    fixture.componentRef.setInput('namespaceStatus', 'ready')
    fixture.componentRef.setInput('namespaceSectionVisible', true)
    fixture.componentRef.setInput('namespaceFiles', [entry('readme.md'), entry('guide.md')])
    fixture.componentRef.setInput('selectable', selectable)
    const toggled = jest.fn()
    fixture.componentInstance.referenceToggled.subscribe(toggled)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const box = (label: string) => el.querySelector<HTMLInputElement>(`input[aria-label="Select ${label}"]`)!
    const reference = (...refs: { scope: ExchangeFileEntryScopeEnum; path: string }[]) => {
      fixture.componentRef.setInput('referenced', refs)
      fixture.detectChanges()
    }
    const bar = () => el.querySelector<HTMLElement>('.exchange-drawer__selection-bar')
    const clear = () => Array.from(bar()!.querySelectorAll('button')).find((b) => b.textContent?.trim() === 'Clear')!
    return { fixture, el, toggled, box, reference, bar, clear }
  }

  it('shows neither checkboxes nor bar unless selectable', () => {
    const { el, bar, reference } = setup(false)
    reference({ scope: NS, path: 'readme.md' })
    expect(el.querySelector('input[type="checkbox"]')).toBeNull()
    expect(bar()).toBeNull()
  })

  it('checks exactly the referenced files, in both scopes', () => {
    const { box, reference } = setup()
    expect(box('readme.md').checked).toBe(false)
    reference({ scope: NS, path: 'readme.md' }, { scope: CASE, path: 'notes/todo.md' })
    expect(box('readme.md').checked).toBe(true)
    expect(box('todo.md').checked).toBe(true)
    expect(box('guide.md').checked).toBe(false)
    reference({ scope: NS, path: 'guide.md' })
    expect(box('readme.md').checked).toBe(false)
    expect(box('todo.md').checked).toBe(false)
    expect(box('guide.md').checked).toBe(true)
  })

  it('does not confuse the same path in the two scopes', () => {
    const { fixture, reference } = setup()
    fixture.componentRef.setInput('caseFiles', [entry('readme.md')])
    fixture.detectChanges()
    reference({ scope: CASE, path: 'readme.md' })
    const [caseBox, namespaceBox] = Array.from<HTMLInputElement>(
      fixture.nativeElement.querySelectorAll('input[aria-label="Select readme.md"]')
    )
    expect(caseBox!.checked).toBe(true)
    expect(namespaceBox!.checked).toBe(false)
  })

  it('emits referenced: true when an unchecked row is checked, with the scope-qualified file', () => {
    const { fixture, toggled, box } = setup()
    box('readme.md').click()
    box('todo.md').click()
    fixture.detectChanges()
    expect(toggled.mock.calls.map(([change]) => change)).toEqual([
      { ref: { scope: NS, path: 'readme.md' }, referenced: true },
      { ref: { scope: CASE, path: 'notes/todo.md' }, referenced: true },
    ])
  })

  it('emits referenced: false when a referenced row is unchecked', () => {
    const { toggled, box, reference } = setup()
    reference({ scope: NS, path: 'readme.md' })
    box('readme.md').click()
    expect(toggled).toHaveBeenCalledWith({ ref: { scope: NS, path: 'readme.md' }, referenced: false })
  })

  it('owns no state: a click the parent does not apply leaves the checkbox as it was', () => {
    const { fixture, box, reference } = setup()
    box('readme.md').click()
    fixture.detectChanges()
    expect(box('readme.md').checked).toBe(false)
    reference({ scope: NS, path: 'readme.md' })
    box('readme.md').click()
    fixture.detectChanges()
    expect(box('readme.md').checked).toBe(true)
  })

  it('counts the referenced files in the bar, which is only there when there are some', () => {
    const { bar, reference } = setup()
    expect(bar()).toBeNull()
    reference({ scope: NS, path: 'readme.md' })
    expect(bar()!.textContent).toContain('1 in message')
    reference({ scope: NS, path: 'readme.md' }, { scope: CASE, path: 'notes/todo.md' })
    expect(bar()!.textContent).toContain('2 in message')
    expect(bar()!.textContent).not.toContain('Add to message')
    reference()
    expect(bar()).toBeNull()
  })

  it('asks to take every referenced file out of the message on Clear, and nothing else', () => {
    const { toggled, reference, clear } = setup()
    reference({ scope: NS, path: 'readme.md' }, { scope: CASE, path: 'notes/todo.md' })
    clear().click()
    expect(toggled.mock.calls.map(([change]) => change)).toEqual([
      { ref: { scope: NS, path: 'readme.md' }, referenced: false },
      { ref: { scope: CASE, path: 'notes/todo.md' }, referenced: false },
    ])
  })

  it('keeps the checks across folder navigation', () => {
    const { fixture, bar, box, reference } = setup()
    reference({ scope: NS, path: 'readme.md' })
    fixture.componentRef.setInput('namespaceFiles', [entry('docs/other.md')])
    fixture.componentRef.setInput('namespaceBreadcrumb', [{ label: 'docs', path: 'docs' }])
    fixture.detectChanges()
    expect(bar()!.textContent).toContain('1 in message')
    expect(box('other.md').checked).toBe(false)
    fixture.componentRef.setInput('namespaceFiles', [entry('readme.md')])
    fixture.componentRef.setInput('namespaceBreadcrumb', [])
    fixture.detectChanges()
    expect(box('readme.md').checked).toBe(true)
  })

  it('checks and toggles rows of the filtered tree by their full path', fakeAsync(() => {
    const { fixture, el, toggled, bar, box, reference } = setup()
    fixture.componentRef.setInput('namespaceManifest', [
      { path: 'docs/api/spec.yaml', filename: 'spec.yaml', size: 1, lastModified: '2026-01-01T00:00:00Z', scope: NS },
    ])
    fixture.componentRef.setInput('namespaceManifestStatus', 'ready')
    const input = el.querySelector<HTMLInputElement>('[data-track="ExchangeDrawer-namespaceFilterInput"]')!
    input.value = 'spec'
    input.dispatchEvent(new Event('input'))
    tick(150)
    fixture.detectChanges()
    expect(el.querySelector('.exchange-drawer__tree')).not.toBeNull()
    expect(box('spec.yaml').checked).toBe(false)
    box('spec.yaml').click()
    expect(toggled).toHaveBeenCalledWith({ ref: { scope: NS, path: 'docs/api/spec.yaml' }, referenced: true })
    reference({ scope: NS, path: 'docs/api/spec.yaml' })
    expect(box('spec.yaml').checked).toBe(true)
    el.querySelector<HTMLButtonElement>('[data-track="ExchangeDrawer-namespaceClearFilter"]')!.click()
    fixture.detectChanges()
    expect(bar()!.textContent).toContain('1 in message')
  }))

  it('hides the bar in the viewer, and shows it again on return', () => {
    const { fixture, bar, reference } = setup()
    reference({ scope: NS, path: 'readme.md' })
    fixture.componentRef.setInput('activeFile', { scope: NS, path: 'readme.md' })
    fixture.detectChanges()
    expect(bar()).toBeNull()
    fixture.componentRef.setInput('activeFile', null)
    fixture.detectChanges()
    expect(bar()!.textContent).toContain('1 in message')
  })
})

describe('ExchangeDrawerComponent file manager', () => {
  const CASE = ExchangeFileEntryScopeEnum.CASE
  const NS = ExchangeFileEntryScopeEnum.NAMESPACE
  const folder = (path: string) => ({ path, name: path.split('/').pop() as string, directory: true })
  const file = (path: string) => ({ path, name: path.split('/').pop() as string, directory: false, size: 1 })

  function setup(write = true) {
    TestBed.resetTestingModule()
    TestBed.configureTestingModule({ imports: [ExchangeDrawerComponent] })
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    fixture.componentRef.setInput('caseStatus', 'ready')
    fixture.componentRef.setInput('caseSectionVisible', true)
    fixture.componentRef.setInput('canWriteCase', write)
    fixture.componentRef.setInput('caseFolders', [folder('docs')])
    fixture.componentRef.setInput('caseFiles', [file('notes.md')])
    fixture.componentRef.setInput('namespaceStatus', 'ready')
    fixture.componentRef.setInput('namespaceSectionVisible', true)
    fixture.componentRef.setInput('canWriteNamespace', write)
    fixture.componentRef.setInput('namespaceFolders', [folder('shared')])
    fixture.componentRef.setInput('namespaceFiles', [file('readme.md')])
    const created = jest.fn()
    const renamed = jest.fn()
    const folderDeleted = jest.fn()
    const folderOpened = jest.fn()
    const downloadedAll = jest.fn()
    fixture.componentInstance.folderCreateRequested.subscribe(created)
    fixture.componentInstance.renameRequested.subscribe(renamed)
    fixture.componentInstance.folderDeleteRequested.subscribe(folderDeleted)
    fixture.componentInstance.folderOpened.subscribe(folderOpened)
    fixture.componentInstance.downloadAllRequested.subscribe(downloadedAll)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const click = (selector: string) => {
      el.querySelector<HTMLButtonElement>(selector)!.click()
      fixture.detectChanges()
    }
    // The actions sit in kebab menus whose panel lives in the CDK overlay (outside the fixture): the trigger is
    // clicked in the drawer, the item is looked up in the document.
    const trigger = (trackId: string) => el.querySelector<HTMLButtonElement>(`[data-track="${trackId}"]`)
    const item = (track: string) => document.querySelector<HTMLButtonElement>(`[data-track="${track}"]`)
    const openMenu = (trackId: string) => {
      trigger(trackId)!.click()
      fixture.detectChanges()
    }
    const act = (trackId: string, track: string) => {
      openMenu(trackId)
      item(track)!.click()
      fixture.detectChanges()
    }
    const menuLabels = () =>
      Array.from(document.querySelectorAll<HTMLElement>('.mat-mdc-menu-panel [role="menuitem"] > span')).map((s) =>
        s.textContent!.trim()
      )
    const nameInput = () => el.querySelector<HTMLInputElement>('.exchange-drawer__name-input')
    const type = (value: string) => {
      const input = nameInput()!
      input.value = value
      input.dispatchEvent(new Event('input'))
      fixture.detectChanges()
    }
    const press = (key: string) => {
      const event = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true })
      nameInput()!.dispatchEvent(event)
      fixture.detectChanges()
      return event
    }
    return {
      fixture,
      el,
      created,
      renamed,
      folderDeleted,
      folderOpened,
      downloadedAll,
      click,
      trigger,
      item,
      openMenu,
      act,
      menuLabels,
      nameInput,
      type,
      press,
    }
  }

  describe('project section', () => {
    it('browses to the path of a crumb of the project breadcrumb, never inside an archive', () => {
      const { fixture, el, folderOpened } = setup()
      fixture.componentRef.setInput('projectSectionVisible', true)
      fixture.componentRef.setInput('projectStatus', 'ready')
      fixture.componentRef.setInput('projectBreadcrumb', [
        { label: 'docs', path: 'docs' },
        { label: 'api', path: 'docs/api' },
      ])
      fixture.detectChanges()

      el.querySelector<HTMLButtonElement>('[data-track="ExchangeFolderNav-ancestor_docs"]')!.click()
      expect(folderOpened).toHaveBeenLastCalledWith({ scope: PROJECT_SCOPE, path: 'docs' })

      el.querySelector<HTMLButtonElement>('[data-track="ExchangeFolderNav-root"]')!.click()
      expect(folderOpened).toHaveBeenLastCalledWith({ scope: PROJECT_SCOPE, path: '' })

      el.querySelector<HTMLButtonElement>('.folder-nav__back')!.click()
      expect(folderOpened).toHaveBeenLastCalledWith({ scope: PROJECT_SCOPE, path: 'docs' })
    })
  })

  describe.each([
    ['case', CASE, 'docs', 'notes.md', 'Case'],
    ['namespace', NS, 'shared', 'readme.md', 'Namespace'],
  ] as const)('%s section', (label, scope, folderName, fileName, title) => {
    const section = `[data-track="ExchangeDrawer-${label}Section"]`
    const sectionMenu = `ExchangeDrawer-${label}Menu`
    const newFolder = `ExchangeDrawer-${label}NewFolder`
    const folderMenu = `ExchangeDrawer-folderMenu_${scope}:${folderName}`
    const folderRename = `ExchangeDrawer-folderRename_${scope}:${folderName}`
    const folderDelete = `ExchangeDrawer-folderDelete_${scope}:${folderName}`
    const folderMove = `ExchangeDrawer-folderMove_${scope}:${folderName}`
    const fileMenu = `ExchangeItem-menu_${scope}:${fileName}`
    const fileRename = `ExchangeItem-rename_${scope}:${fileName}`

    it('offers the folder and section menus to a writer, and the folder menu to nobody else', () => {
      const writer = setup(true)
      expect(writer.trigger(sectionMenu)).not.toBeNull()
      expect(writer.trigger(folderMenu)).not.toBeNull()
      expect(writer.trigger(sectionMenu)?.getAttribute('aria-label')).toBe(`${title} files actions`)
      expect(writer.trigger(folderMenu)?.getAttribute('aria-label')).toBe(`Actions for folder ${folderName}`)

      const reader = setup(false)
      expect(reader.trigger(folderMenu)).toBeNull()
      // a reader only keeps Download all in the header menu
      reader.openMenu(sectionMenu)
      expect(reader.menuLabels()).toEqual(['Download all'])
      expect(reader.item(newFolder)).toBeNull()
      expect(reader.el.querySelector(`${section} [data-track="${fileMenu}"]`)).not.toBeNull()
    })

    it('keeps Sort and Upload visible in the header, and moves Create folder and Download all into the menu', () => {
      const { el, openMenu, menuLabels } = setup()
      const header = el.querySelector(`${section} .exchange-drawer__section-actions`)!
      expect(header.querySelector(`[data-track="ExchangeDrawer-${label}Sort"]`)).not.toBeNull()
      expect(header.querySelector('ds-icon-button[icon="upload_file"]')).not.toBeNull()
      expect(header.querySelector('ds-icon-button[icon="create_new_folder"]')).toBeNull()
      expect(header.querySelector('ds-icon-button[icon="download"]')).toBeNull()
      openMenu(sectionMenu)
      expect(menuLabels()).toEqual(['Create folder', 'Download all'])
    })

    it('has no header menu when the scope is empty and read-only', () => {
      const { fixture, trigger } = setup(false)
      fixture.componentRef.setInput(`${label}Folders`, [])
      fixture.componentRef.setInput(`${label}Files`, [])
      fixture.detectChanges()
      expect(trigger(sectionMenu)).toBeNull()
    })

    it('lists Move to folder, Rename and Delete in the folder menu', () => {
      const { openMenu, menuLabels, item } = setup()
      openMenu(folderMenu)
      expect(menuLabels()).toEqual(['Move to folder…', 'Rename', 'Delete'])
      expect(item(folderMove)).not.toBeNull()
      expect(item(folderDelete)?.getAttribute('data-variant')).toBe('danger')
    })

    it('opening a folder menu does not open the folder, while its button does', () => {
      const { el, folderOpened, openMenu } = setup()
      openMenu(folderMenu)
      expect(folderOpened).not.toHaveBeenCalled()
      el.querySelector<HTMLButtonElement>(`[data-track="ExchangeDrawer-folder_${scope}:${folderName}"]`)!.click()
      expect(folderOpened).toHaveBeenCalledWith({ scope, path: folderName })
    })

    it('downloads everything from the section menu', () => {
      const { act, downloadedAll } = setup()
      act(sectionMenu, `ExchangeDrawer-${label}DownloadAll`)
      expect(downloadedAll).toHaveBeenCalledWith(scope)
    })

    it('creates a folder: validates locally, then emits the trimmed name for the scope', () => {
      const { el, created, act, nameInput, type, press } = setup()
      act(sectionMenu, newFolder)
      expect(nameInput()?.getAttribute('aria-label')).toBe('New folder at root')
      expect(nameInput()?.placeholder).toBe('New folder at root')

      type('a/b')
      press('Enter')
      expect(created).not.toHaveBeenCalled()
      expect(el.querySelector('.exchange-drawer__name-error')?.textContent).toContain('cannot contain')

      type('  drafts  ')
      press('Enter')
      expect(created).toHaveBeenCalledWith({ scope, name: 'drafts' })
    })

    it('says in the form where a new folder goes, when browsing a subfolder', () => {
      const { fixture, act, nameInput } = setup()
      fixture.componentRef.setInput(`${label}Breadcrumb`, [{ label: 'docs', path: 'docs' }])
      fixture.detectChanges()
      act(sectionMenu, newFolder)
      expect(nameInput()?.placeholder).toBe('New folder in docs')
      expect(nameInput()?.getAttribute('aria-label')).toBe('New folder in docs')
    })

    it('renames a folder: the form starts with the current name, and an unchanged name emits nothing', () => {
      const { renamed, act, nameInput, press } = setup()
      act(folderMenu, folderRename)
      expect(nameInput()?.value).toBe(folderName)
      press('Enter')
      expect(renamed).not.toHaveBeenCalled()
      expect(nameInput()).toBeNull()
    })

    it('renames a folder and a file with the scope-qualified ref', () => {
      const { fixture, renamed, act, type, press } = setup()
      act(folderMenu, folderRename)
      type('renamed')
      press('Enter')
      expect(renamed).toHaveBeenLastCalledWith({ ref: { scope, path: folderName }, newName: 'renamed' })
      fixture.componentRef.setInput('nameFormClosedSeq', 1)
      fixture.detectChanges()

      act(fileMenu, fileRename)
      type('other.md')
      press('Enter')
      expect(renamed).toHaveBeenLastCalledWith({ ref: { scope, path: fileName }, newName: 'other.md' })
    })

    it('asks to delete a folder without deleting it itself', () => {
      const { folderDeleted, act } = setup()
      act(folderMenu, folderDelete)
      expect(folderDeleted).toHaveBeenCalledWith({ scope, path: folderName })
    })
  })

  it('puts the focus in the name input after Create folder is chosen in the menu', fakeAsync(() => {
    const { fixture, el, act, nameInput } = setup()
    document.body.appendChild(el)
    act('ExchangeDrawer-caseMenu', 'ExchangeDrawer-caseNewFolder')
    tick(0)
    fixture.detectChanges()
    tick(0)
    expect(document.activeElement).toBe(nameInput())
    el.remove()
  }))

  it('cancels on Escape without letting the key reach the panel, and with the Cancel button', () => {
    const { fixture, click, act, nameInput, press } = setup()
    act('ExchangeDrawer-caseMenu', 'ExchangeDrawer-caseNewFolder')
    const escape = press('Escape')
    expect(escape.defaultPrevented).toBe(true)
    expect(nameInput()).toBeNull()

    act('ExchangeDrawer-caseMenu', 'ExchangeDrawer-caseNewFolder')
    click('[data-track="ExchangeDrawer-nameCancel"]')
    expect(nameInput()).toBeNull()
    fixture.destroy()
  })

  it('submits with the Save button', () => {
    const { created, click, act, type } = setup()
    act('ExchangeDrawer-caseMenu', 'ExchangeDrawer-caseNewFolder')
    type('reports')
    click('[data-track="ExchangeDrawer-nameSave"]')
    expect(created).toHaveBeenCalledWith({ scope: CASE, name: 'reports' })
  })

  it('shows the server error for the name that was sent, not for the next one, and closes when told', () => {
    const { fixture, el, act, type, press, nameInput } = setup()
    act('ExchangeDrawer-caseMenu', 'ExchangeDrawer-caseNewFolder')
    type('docs')
    press('Enter')
    fixture.componentRef.setInput('nameFormError', 'An item with this name already exists.')
    fixture.detectChanges()
    expect(el.querySelector('.exchange-drawer__name-error')?.textContent).toContain('already exists')
    expect(nameInput()?.getAttribute('aria-invalid')).toBe('true')

    type('docs2')
    expect(el.querySelector('.exchange-drawer__name-error')).toBeNull()

    fixture.componentRef.setInput('nameFormClosedSeq', 1)
    fixture.detectChanges()
    expect(nameInput()).toBeNull()
  })

  it('closes the form when its scope becomes read-only', () => {
    const { fixture, act, nameInput } = setup()
    act('ExchangeDrawer-caseMenu', 'ExchangeDrawer-caseNewFolder')
    expect(nameInput()).not.toBeNull()
    fixture.componentRef.setInput('canWriteCase', false)
    fixture.detectChanges()
    expect(nameInput()).toBeNull()
  })

  it('hints at creating a folder in an empty, writable section', () => {
    const { fixture, el } = setup()
    fixture.componentRef.setInput('caseFolders', [])
    fixture.componentRef.setInput('caseFiles', [])
    fixture.detectChanges()
    expect(el.textContent).toContain('Upload a file or create a folder.')
  })
})

describe('ExchangeDrawerComponent drag & drop move', () => {
  const CASE = ExchangeFileEntryScopeEnum.CASE
  const NS = ExchangeFileEntryScopeEnum.NAMESPACE
  const folder = (path: string) => ({ path, name: path.split('/').pop() as string, directory: true })
  const file = (path: string) => ({ path, name: path.split('/').pop() as string, directory: false, size: 1 })

  function setup(write = true) {
    TestBed.resetTestingModule()
    TestBed.configureTestingModule({ imports: [ExchangeDrawerComponent] })
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    fixture.componentRef.setInput('caseStatus', 'ready')
    fixture.componentRef.setInput('caseSectionVisible', true)
    fixture.componentRef.setInput('canWriteCase', write)
    fixture.componentRef.setInput('caseFolders', [folder('docs')])
    fixture.componentRef.setInput('caseFiles', [file('notes.md')])
    fixture.componentRef.setInput('namespaceStatus', 'ready')
    fixture.componentRef.setInput('namespaceSectionVisible', true)
    fixture.componentRef.setInput('canWriteNamespace', write)
    fixture.componentRef.setInput('namespaceFolders', [folder('shared')])
    fixture.componentRef.setInput('namespaceFiles', [file('readme.md')])
    const moved = jest.fn()
    const uploaded = jest.fn()
    fixture.componentInstance.moveRequested.subscribe(moved)
    fixture.componentInstance.uploadRequested.subscribe(uploaded)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const drag = TestBed.inject(ExchangeDragService)
    const nameInput = () => el.querySelector<HTMLInputElement>('.exchange-drawer__name-input')
    const type = (value: string) => {
      const input = nameInput()!
      input.value = value
      input.dispatchEvent(new Event('input'))
      fixture.detectChanges()
    }
    const press = (key: string) => {
      nameInput()!.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }))
      fixture.detectChanges()
    }
    const dispatch = (element: Element, name: string, types: string[], files: File[] = []) => {
      const event = new Event(name, { bubbles: true, cancelable: true })
      Object.defineProperty(event, 'dataTransfer', { value: { types, files, dropEffect: 'none' } })
      element.dispatchEvent(event)
      fixture.detectChanges()
      return event
    }
    return { fixture, el, moved, uploaded, drag, nameInput, type, press, dispatch }
  }

  const caseFolderRow = '[data-track="ExchangeDrawer-caseSection"] .exchange-drawer__folder-row'
  // The "Move to folder…" items sit in kebab menus: a trigger in the drawer, the item in the CDK overlay.
  const chooseMove = (
    fixture: { detectChanges: () => void },
    el: HTMLElement,
    triggerTrack: string,
    itemTrack: string
  ) => {
    el.querySelector<HTMLButtonElement>(`[data-track="${triggerTrack}"]`)!.click()
    fixture.detectChanges()
    document.querySelector<HTMLButtonElement>(`[data-track="${itemTrack}"]`)!.click()
    fixture.detectChanges()
  }
  const moveFolder = (fixture: { detectChanges: () => void }, el: HTMLElement) =>
    chooseMove(fixture, el, 'ExchangeDrawer-folderMenu_CASE:docs', 'ExchangeDrawer-folderMove_CASE:docs')

  it('makes the folder rows of a writer draggable, and not those of a reader', () => {
    expect(setup(true).el.querySelector(caseFolderRow)?.getAttribute('draggable')).toBe('true')
    expect(setup(false).el.querySelector(caseFolderRow)?.hasAttribute('draggable')).toBe(false)
  })

  it('moves a dropped item into the folder row', () => {
    const { el, moved, drag, dispatch } = setup()
    drag.source.set({ scope: CASE, path: 'notes.md', directory: false })

    dispatch(el.querySelector(caseFolderRow)!, 'drop', [EXCHANGE_DRAG_TYPE])

    expect(moved).toHaveBeenCalledWith({
      ref: { scope: CASE, path: 'notes.md' },
      toDirectory: 'docs',
      source: 'drag',
    })
  })

  it('does not take an item of the other scope', () => {
    const { el, moved, drag, dispatch } = setup()
    drag.source.set({ scope: NS, path: 'readme.md', directory: false })

    dispatch(el.querySelector(caseFolderRow)!, 'drop', [EXCHANGE_DRAG_TYPE])

    expect(moved).not.toHaveBeenCalled()
  })

  it('uploads files dropped on a folder row into that folder', () => {
    const { el, uploaded, dispatch } = setup()
    const dropped = new File(['x'], 'x.txt')

    dispatch(el.querySelector(caseFolderRow)!, 'drop', ['Files'], [dropped])

    expect(uploaded).toHaveBeenCalledWith({ scope: CASE, files: [dropped], directory: 'docs' })
  })

  it('uploads files dropped on the section into the folder being browsed', () => {
    const { fixture, el, uploaded, dispatch } = setup()
    fixture.componentRef.setInput('caseBreadcrumb', [{ label: 'docs', path: 'docs' }])
    fixture.detectChanges()
    const dropped = new File(['x'], 'x.txt')

    dispatch(
      el.querySelector('[data-track="ExchangeDrawer-caseSection"] .exchange-drawer__section-body')!,
      'drop',
      ['Files'],
      [dropped]
    )

    expect(uploaded).toHaveBeenCalledWith({ scope: CASE, files: [dropped], directory: 'docs' })
  })

  it('does not upload files dropped on a reader section', () => {
    const { el, uploaded, dispatch } = setup(false)

    dispatch(
      el.querySelector('[data-track="ExchangeDrawer-caseSection"] .exchange-drawer__section-body')!,
      'drop',
      ['Files'],
      [new File(['x'], 'x.txt')]
    )

    expect(uploaded).not.toHaveBeenCalled()
  })

  it('keeps the browser from opening files dropped outside any folder', () => {
    const { el, dispatch } = setup()
    const event = dispatch(el.querySelector('.ds-side-panel__header')!, 'drop', ['Files'])
    expect(event.defaultPrevented).toBe(true)
  })

  describe('"Move to…" form', () => {
    it('starts at the current parent of a folder and emits the typed destination', () => {
      const { fixture, el, moved, nameInput, type, press } = setup()
      moveFolder(fixture, el)
      expect(nameInput()?.value).toBe('')
      expect(nameInput()?.getAttribute('aria-label')).toBe('Move docs to folder')
      expect(nameInput()?.placeholder).toBe('Destination folder (empty = root)')
      expect(el.querySelector('.exchange-drawer__name-label')?.textContent?.trim()).toBe('Move docs to folder:')
      expect(el.querySelector('.exchange-drawer__name-label')?.getAttribute('for')).toBe(nameInput()?.id)

      type('/archive/2026/')
      press('Enter')

      expect(moved).toHaveBeenCalledWith({
        ref: { scope: CASE, path: 'docs' },
        toDirectory: 'archive/2026',
        source: 'form',
      })
    })

    it('moves a file from its list row, starting at its folder', () => {
      const { fixture, el, moved, nameInput, type, press } = setup()
      fixture.componentRef.setInput('caseFiles', [file('docs/guide.md')])
      fixture.detectChanges()
      chooseMove(fixture, el, 'ExchangeItem-menu_CASE:docs/guide.md', 'ExchangeItem-move_CASE:docs/guide.md')
      expect(nameInput()?.value).toBe('docs')

      type('')
      press('Enter')

      expect(moved).toHaveBeenCalledWith({
        ref: { scope: CASE, path: 'docs/guide.md' },
        toDirectory: '',
        source: 'form',
      })
    })

    it('refuses a folder moved into itself or its child, without emitting', () => {
      const { fixture, el, moved, type, press } = setup()
      moveFolder(fixture, el)

      type('docs/sub')
      press('Enter')

      expect(moved).not.toHaveBeenCalled()
      expect(el.querySelector('.exchange-drawer__name-error')?.textContent).toContain('cannot be moved into itself')
    })

    it('refuses an invalid destination without emitting', () => {
      const { fixture, el, moved, type, press } = setup()
      moveFolder(fixture, el)

      type('a/../b')
      press('Enter')

      expect(moved).not.toHaveBeenCalled()
      expect(el.querySelector('.exchange-drawer__name-error')).not.toBeNull()
    })

    it('closes without emitting when the destination is the current folder', () => {
      const { fixture, el, moved, nameInput, press } = setup()
      moveFolder(fixture, el)

      press('Enter')

      expect(moved).not.toHaveBeenCalled()
      expect(nameInput()).toBeNull()
    })

    it('offers no "Move to folder…" to a reader', () => {
      const { el } = setup(false)
      expect(el.querySelector('[data-track^="ExchangeDrawer-folderMenu_"]')).toBeNull()
      expect(el.querySelector('[data-track^="ExchangeItem-menu_"]')).not.toBeNull()
      el.querySelector<HTMLButtonElement>('[data-track^="ExchangeItem-menu_"]')!.click()
      expect(document.querySelector('[data-track^="ExchangeItem-move_"]')).toBeNull()
    })
  })
})

describe('ExchangeDrawerComponent sort control', () => {
  const CASE = ExchangeFileEntryScopeEnum.CASE
  const NS = ExchangeFileEntryScopeEnum.NAMESPACE
  const entry = (path: string) => ({ path, name: path.split('/').pop() as string, directory: false, size: 1 })

  function setup() {
    TestBed.configureTestingModule({ imports: [ExchangeDrawerComponent] })
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    fixture.componentRef.setInput('caseStatus', 'ready')
    fixture.componentRef.setInput('caseSectionVisible', true)
    fixture.componentRef.setInput('caseFiles', [entry('b.txt'), entry('a.txt')])
    fixture.componentRef.setInput('namespaceStatus', 'ready')
    fixture.componentRef.setInput('namespaceSectionVisible', true)
    fixture.componentRef.setInput('namespaceFiles', [entry('shared.md')])
    const changed = jest.fn()
    fixture.componentInstance.sortChanged.subscribe(changed)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const button = (scope: 'case' | 'namespace') =>
      el.querySelector<HTMLElement>(`[data-track="ExchangeDrawer-${scope}Sort"]`)
    return { fixture, el, changed, button }
  }

  it('offers the sort to switch to last modified, with the current order in its name', () => {
    const { button, changed } = setup()

    const control = button('case')!
    expect(control.getAttribute('aria-label')).toBe('Sorted by name. Sort by last modified')
    expect(control.textContent).toContain('sort_by_alpha')
    control.click()

    expect(changed).toHaveBeenCalledWith({ scope: CASE, sort: 'MODIFIED' })
  })

  it('shows the last modified order and switches back to the name', () => {
    const { fixture, button, changed } = setup()
    fixture.componentRef.setInput('namespaceSort', 'MODIFIED')
    fixture.detectChanges()

    const control = button('namespace')!
    expect(control.getAttribute('aria-label')).toBe('Sorted by last modified. Sort by name')
    expect(control.textContent).toContain('schedule')
    control.click()

    expect(changed).toHaveBeenCalledWith({ scope: NS, sort: 'NAME' })
    // the case section was not touched
    expect(button('case')!.getAttribute('aria-label')).toBe('Sorted by name. Sort by last modified')
  })

  it('is not offered on an empty section', () => {
    const { fixture, button } = setup()
    fixture.componentRef.setInput('caseFiles', [])
    fixture.detectChanges()
    expect(button('case')).toBeNull()
  })

  it.each([
    ['case', 'Filter case files by name or path'],
    ['namespace', 'Filter namespace files by name or path'],
  ] as const)(
    'is hidden while a %s filter query is active',
    fakeAsync((scope, label) => {
      const { fixture, el, button } = setup()
      expect(button(scope)).not.toBeNull()
      const input = el.querySelector<HTMLInputElement>(`input[aria-label="${label}"]`)!
      input.value = 'a'
      input.dispatchEvent(new Event('input'))
      tick(150)
      fixture.detectChanges()
      expect(button(scope)).toBeNull()
      el.querySelector<HTMLButtonElement>(`[data-track="ExchangeDrawer-${scope}ClearFilter"]`)!.click()
      fixture.detectChanges()
      expect(button(scope)).not.toBeNull()
    })
  )

  describe('Git-deleted rows of the case section', () => {
    const gitChanges = [{ path: 'repo/gone.txt', status: 'DELETED' }]
    const rowNames = (el: HTMLElement) =>
      Array.from(el.querySelectorAll('agentos-exchange-item .exchange-item__main')).map((row) =>
        (row.textContent ?? '').trim()
      )

    function withDeleted(sort: 'NAME' | 'MODIFIED') {
      const { fixture, el } = setup()
      fixture.componentRef.setInput('caseSort', sort)
      fixture.componentRef.setInput('caseBreadcrumb', [{ label: 'repo', path: 'repo' }])
      fixture.componentRef.setInput('caseFiles', [entry('repo/z-recent.txt'), entry('repo/a-old.txt')])
      // Git changes reach the drawer through the environment panel: drive the computed directly.
      const drawer = fixture.componentInstance as unknown as { environment: { set: (v: unknown) => void } }
      drawer.environment.set({
        scope: { id: 'c-1' },
        view: { equipped: true, status: 'READY', changes: { files: gitChanges } },
      })
      fixture.componentRef.setInput('caseId', 'c-1')
      fixture.detectChanges()
      return el
    }

    it('are placed after the listed rows, which keep the server order, by last modified', () => {
      const el = withDeleted('MODIFIED')
      const names = rowNames(el)
      expect(names.findIndex((name) => name.includes('z-recent'))).toBeLessThan(
        names.findIndex((name) => name.includes('a-old'))
      )
      expect(names.findIndex((name) => name.includes('a-old'))).toBeLessThan(
        names.findIndex((name) => name.includes('gone'))
      )
    })

    it('are sorted among the others by name', () => {
      const el = withDeleted('NAME')
      const names = rowNames(el)
      expect(names.findIndex((name) => name.includes('a-old'))).toBeLessThan(
        names.findIndex((name) => name.includes('gone'))
      )
      expect(names.findIndex((name) => name.includes('gone'))).toBeLessThan(
        names.findIndex((name) => name.includes('z-recent'))
      )
    })
  })
})

describe('ExchangeDrawerComponent directory controls', () => {
  it('distinguishes workspace preparation from file loading errors', () => {
    TestBed.configureTestingModule({ imports: [ExchangeDrawerComponent] })
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    fixture.componentRef.setInput('caseSectionVisible', true)
    fixture.componentRef.setInput('caseStatus', 'preparing')
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).toContain('Preparing workspace')
    expect(fixture.nativeElement.querySelector('ds-spinner')).not.toBeNull()
    expect(fixture.nativeElement.querySelector('.exchange-drawer__retry')).toBeNull()

    fixture.componentRef.setInput('caseStatus', 'error')
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).not.toContain('Preparing workspace')
    expect(fixture.nativeElement.querySelector('ds-spinner')).toBeNull()
    expect(fixture.nativeElement.querySelector('.exchange-drawer__retry')).not.toBeNull()
  })

  it('renders reachable load-more controls for both scopes and keeps folder-only downloads available', async () => {
    await TestBed.configureTestingModule({ imports: [ExchangeDrawerComponent] }).compileComponents()
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    for (const scope of ['case', 'namespace']) {
      fixture.componentRef.setInput(`${scope}Status`, 'ready')
      fixture.componentRef.setInput(`${scope}SectionVisible`, true)
      fixture.componentRef.setInput(`${scope}HasMore`, true)
      fixture.componentRef.setInput(`${scope}Folders`, [{ path: 'nested', name: 'nested', directory: true }])
    }
    const more = jest.fn()
    fixture.componentInstance.loadMoreRequested.subscribe(more)
    fixture.detectChanges()
    const buttons = Array.from(fixture.nativeElement.querySelectorAll('button')) as HTMLButtonElement[]
    const loadMore = buttons.filter((button) => button.textContent?.trim() === 'Load more files')
    expect(loadMore).toHaveLength(2)
    loadMore[0]!.click()
    loadMore[1]!.click()
    expect(more.mock.calls).toEqual([[ExchangeFileEntryScopeEnum.CASE], [ExchangeFileEntryScopeEnum.NAMESPACE]])
    expect(fixture.nativeElement.querySelector('[data-track="ExchangeDrawer-caseMenu"]')).not.toBeNull()
    expect(fixture.nativeElement.querySelector('[data-track="ExchangeDrawer-namespaceMenu"]')).not.toBeNull()
    fixture.componentRef.setInput('caseFolders', [])
    fixture.componentRef.setInput('caseBreadcrumb', [{ label: 'empty', path: 'empty' }])
    fixture.componentRef.setInput('namespaceLoadingMore', true)
    fixture.detectChanges()
    expect(loadMore[1]!.disabled).toBe(true)
    expect(fixture.nativeElement.querySelector('[data-track="ExchangeDrawer-caseMenu"]')).not.toBeNull()
  })
  it('mounts the Git/participant observer only while Files is visible and cancels it on close', fakeAsync(() => {
    const request = new Subject<ExchangeEnvironment>()
    const get = jest.fn().mockReturnValue(request)
    const workspace = new BehaviorSubject({
      view: { equipped: true, rootCaseId: 'root', status: 'READY' },
    })
    TestBed.configureTestingModule({
      imports: [ExchangeDrawerComponent],
      providers: [
        { provide: ExchangeEnvironmentService, useValue: { get } },
        { provide: CaseWorkspaceService, useValue: { enabled$: of(true), watch: () => workspace } },
        { provide: MatDialog, useValue: { open: jest.fn() } },
      ],
    })
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    fixture.componentRef.setInput('caseId', 'root')
    fixture.componentRef.setInput('caseStatus', 'ready')
    fixture.componentRef.setInput('namespaceStatus', 'ready')
    fixture.componentRef.setInput('caseSectionVisible', true)
    fixture.detectChanges()
    tick(10000)
    expect(get).not.toHaveBeenCalled()
    fixture.componentRef.setInput('environmentActive', true)
    fixture.detectChanges()
    tick(0)
    expect(get).toHaveBeenCalledTimes(1)
    expect(request.observed).toBe(true)
    tick(20000)
    expect(get).toHaveBeenCalledTimes(1) // A slow request is never overlapped or restarted.
    request.next({ equipped: true, status: 'READY', branch: 'feature/test' })
    request.complete()
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).toContain('feature/test')
    expect(fixture.nativeElement.textContent).not.toContain('Refresh Git status')
    fixture.componentRef.setInput('canWriteCase', true)
    fixture.detectChanges()
    expect(fixture.nativeElement.textContent).toContain('Refresh Git status')
    tick(10000)
    const pending = new Subject<ExchangeEnvironment>()
    get.mockReturnValue(pending)
    tick(10000)
    expect(pending.observed).toBe(true)
    fixture.componentRef.setInput('environmentActive', false)
    fixture.detectChanges()
    expect(pending.observed).toBe(false)
    expect(workspace.observed).toBe(false)
    const calls = get.mock.calls.length
    tick(20000)
    expect(get).toHaveBeenCalledTimes(calls)
    expect(fixture.nativeElement.querySelector('agentos-exchange-environment')).toBeNull()
    fixture.destroy()
  }))
})

describe('ExchangeDrawerComponent zip archives', () => {
  const CASE = ExchangeFileEntryScopeEnum.CASE
  const NS = ExchangeFileEntryScopeEnum.NAMESPACE
  const folder = (path: string) => ({ path, name: path.split('/').pop() as string, directory: true })
  const file = (path: string) => ({ path, name: path.split('/').pop() as string, directory: false, size: 1 })

  /** A drawer on the real listing (a zip next to a folder), or inside the archive `docs/report.zip`. */
  function setup(options: { write?: boolean; archive?: boolean } = {}) {
    const { write = true, archive = false } = options
    TestBed.resetTestingModule()
    TestBed.configureTestingModule({ imports: [ExchangeDrawerComponent] })
    const fixture = TestBed.createComponent(ExchangeDrawerComponent)
    const inside = archive ? 'docs/report.zip' : null
    for (const scope of ['case', 'namespace']) {
      fixture.componentRef.setInput(`${scope}Status`, 'ready')
      fixture.componentRef.setInput(`${scope}SectionVisible`, true)
      fixture.componentRef.setInput(`canWrite${scope === 'case' ? 'Case' : 'Namespace'}`, write)
      fixture.componentRef.setInput(`${scope}Archive`, inside)
    }
    const entries = archive
      ? { folders: [folder('sub')], files: [file('sub.md'), file('inner.zip')] }
      : { folders: [folder('docs')], files: [file('docs/report.zip'), file('notes.md')] }
    fixture.componentRef.setInput('caseFolders', entries.folders)
    fixture.componentRef.setInput('caseFiles', entries.files)
    fixture.componentRef.setInput('namespaceFolders', entries.folders)
    fixture.componentRef.setInput('namespaceFiles', entries.files)
    if (archive) {
      const crumbs = [
        { label: 'docs', path: 'docs' },
        { label: 'report.zip', path: '', archive: 'docs/report.zip' },
      ]
      fixture.componentRef.setInput('caseBreadcrumb', crumbs)
      fixture.componentRef.setInput('namespaceBreadcrumb', crumbs)
    }
    const opened = jest.fn()
    const selected = jest.fn()
    const extracted = jest.fn()
    const downloaded = jest.fn()
    fixture.componentInstance.folderOpened.subscribe(opened)
    fixture.componentInstance.fileSelected.subscribe(selected)
    fixture.componentInstance.extractRequested.subscribe(extracted)
    fixture.componentInstance.downloadRequested.subscribe(downloaded)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const section = (name: 'case' | 'namespace') =>
      el.querySelector<HTMLElement>(`[data-track="ExchangeDrawer-${name}Section"]`)!
    return { fixture, el, section, opened, selected, extracted, downloaded }
  }

  describe.each([
    ['case', CASE],
    ['namespace', NS],
  ] as const)('%s section', (name, scope) => {
    it('opens a zip file as a read-only folder instead of previewing it', () => {
      const { section, opened, selected } = setup()

      section(name).querySelector<HTMLElement>('.exchange-item__main[data-exchange-path="docs/report.zip"]')!.click()

      expect(opened).toHaveBeenCalledWith({ scope, path: '', archive: 'docs/report.zip' })
      expect(selected).not.toHaveBeenCalled()
    })

    it('still previews an ordinary file', () => {
      const { section, opened, selected } = setup()

      section(name).querySelector<HTMLElement>('.exchange-item__main[data-exchange-path="notes.md"]')!.click()

      expect(selected).toHaveBeenCalledWith({ scope, path: 'notes.md' })
      expect(opened).not.toHaveBeenCalled()
    })

    it('offers Extract on a zip of the listing to a writer only', () => {
      const writer = setup({ write: true })
      writer
        .section(name)
        .querySelector<HTMLButtonElement>(`[data-track="ExchangeItem-menu_${scope}:docs/report.zip"]`)!
        .click()
      writer.fixture.detectChanges()
      expect(document.querySelector(`[data-track="ExchangeItem-extract_${scope}:docs/report.zip"]`)).not.toBeNull()
      TestBed.resetTestingModule()

      const reader = setup({ write: false })
      reader
        .section(name)
        .querySelector<HTMLButtonElement>(`[data-track="ExchangeItem-menu_${scope}:docs/report.zip"]`)!
        .click()
      reader.fixture.detectChanges()
      expect(document.querySelector(`[data-track="ExchangeItem-extract_${scope}:docs/report.zip"]`)).toBeNull()
    })

    describe('inside an archive', () => {
      it('is read-only: the badge says so, with no Upload, no Create folder, no Download all and no filter', () => {
        const { section, el } = setup({ archive: true })
        const root = section(name)

        expect(root.textContent).toContain('Archive · read-only')
        expect(root.querySelector('[title="Upload a file"]')).toBeNull()
        expect(root.querySelector('input[type="search"]')).toBeNull()
        expect(root.querySelector(`[data-track="ExchangeDrawer-${name}Menu"]`)).toBeNull()
        expect(el.querySelector('.exchange-drawer__name-form')).toBeNull()
      })

      it('has no folder menu, no drag source and no drop target on the folders', () => {
        const { section } = setup({ archive: true })
        const row = section(name).querySelector<HTMLElement>('.exchange-drawer__folder-row')!

        expect(row.querySelector('ds-kebab-menu')).toBeNull()
        expect(row.getAttribute('draggable')).not.toBe('true')
      })

      it('opens a folder of the archive with the archive', () => {
        const { section, opened } = setup({ archive: true })

        section(name).querySelector<HTMLButtonElement>('.exchange-drawer__folder')!.click()

        expect(opened).toHaveBeenCalledWith({ scope, path: 'sub', archive: 'docs/report.zip' })
      })

      it('emits the archive with the file it opens, so that the viewer reads it from there', () => {
        const { section, selected } = setup({ archive: true })

        section(name).querySelector<HTMLElement>('.exchange-item__main[data-exchange-path="sub.md"]')!.click()

        expect(selected).toHaveBeenCalledWith({ scope, path: 'sub.md', archive: 'docs/report.zip' })
      })

      it('treats a nested zip as a plain file, previewed as such', () => {
        const { section, selected, opened } = setup({ archive: true })

        section(name).querySelector<HTMLElement>('.exchange-item__main[data-exchange-path="inner.zip"]')!.click()

        expect(selected).toHaveBeenCalledWith({ scope, path: 'inner.zip', archive: 'docs/report.zip' })
        expect(opened).not.toHaveBeenCalled()
      })

      it('carries the archive on a download, and offers no write action on the rows', () => {
        const { section, downloaded, fixture } = setup({ archive: true })
        section(name).querySelector<HTMLButtonElement>(`[data-track="ExchangeItem-menu_${scope}:sub.md"]`)!.click()
        fixture.detectChanges()

        expect(document.querySelector(`[data-track="ExchangeItem-rename_${scope}:sub.md"]`)).toBeNull()
        expect(document.querySelector(`[data-track="ExchangeItem-delete_${scope}:sub.md"]`)).toBeNull()
        expect(document.querySelector(`[data-track="ExchangeItem-extract_${scope}:inner.zip"]`)).toBeNull()
        document.querySelector<HTMLButtonElement>(`[data-track="ExchangeItem-download_${scope}:sub.md"]`)!.click()
        expect(downloaded).toHaveBeenCalledWith({ scope, path: 'sub.md', archive: 'docs/report.zip' })
      })

      it('offers Extract in the header to a writer, naming the folder it creates', () => {
        const { section, extracted, fixture } = setup({ archive: true, write: true })
        const button = section(name).querySelector<HTMLButtonElement>(`[data-track="ExchangeDrawer-${name}Extract"]`)

        expect(button).not.toBeNull()
        expect(button!.getAttribute('title')).toBe('Extract to "report/"')
        button!.click()
        fixture.detectChanges()

        expect(extracted).toHaveBeenCalledWith({ scope, path: 'docs/report.zip' })
      })

      it('offers no Extract to a reader', () => {
        const { section } = setup({ archive: true, write: false })

        expect(section(name).querySelector(`[data-track="ExchangeDrawer-${name}Extract"]`)).toBeNull()
        expect(section(name).textContent).toContain('Archive · read-only')
      })
    })
  })

  it('shows why the archive was left, as an alert', () => {
    const { fixture, el } = setup()
    fixture.componentRef.setInput('caseArchiveError', 'This archive could not be opened.')
    fixture.detectChanges()

    expect(el.querySelector('[role="alert"]')?.textContent).toContain('This archive could not be opened.')
  })

  it('does not offer the selection composer in the viewer on an entry of an archive', () => {
    const { fixture } = setup({ archive: true })
    fixture.componentRef.setInput('contentStatus', 'ready')
    fixture.componentRef.setInput('selectedContent', 'inside')
    fixture.componentRef.setInput('activeFile', { scope: CASE, path: 'sub.md', archive: 'docs/report.zip' })
    fixture.detectChanges()

    const viewer = fixture.debugElement.query(By.directive(ExchangeContentViewerComponent))
    expect(viewer.componentInstance.selectionActions()).toBe(false)

    fixture.componentRef.setInput('activeFile', { scope: CASE, path: 'notes.md' })
    fixture.detectChanges()
    const real = fixture.debugElement.query(By.directive(ExchangeContentViewerComponent))
    expect(real.componentInstance.selectionActions()).toBe(true)
  })
})
