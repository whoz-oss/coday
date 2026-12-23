import { TestBed } from '@angular/core/testing'
import { ExchangeFileEntryScopeEnum, PROJECT_SCOPE } from '@whoz-oss/agentos-api-client'
import { ExchangeFileListComponent } from './exchange-file-list.component'

describe('Exchange file list move to another place (#2121)', () => {
  beforeEach(() => TestBed.configureTestingModule({ imports: [ExchangeFileListComponent] }))

  function render(transferable: boolean | undefined) {
    const fixture = TestBed.createComponent(ExchangeFileListComponent)
    fixture.componentRef.setInput('scope', PROJECT_SCOPE)
    fixture.componentRef.setInput('rows', [{ path: 'MEMORY.md', filename: 'MEMORY.md', meta: '', icon: 'description' }])
    if (transferable !== undefined) fixture.componentRef.setInput('transferable', transferable)
    const requested = jest.fn()
    fixture.componentInstance.transferRequested.subscribe(requested)
    fixture.detectChanges()
    return { fixture, requested }
  }

  it('hands the host the file with its scope, project files included', () => {
    const { fixture, requested } = render(true)
    const item = fixture.debugElement.query((el) => el.name === 'agentos-exchange-item')

    item.componentInstance.transferRequested.emit()

    expect(requested).toHaveBeenCalledWith({ scope: PROJECT_SCOPE, path: 'MEMORY.md' })
  })

  it.each([true, false, undefined])('relays transferable=%s to every row', (value) => {
    const { fixture } = render(value)
    const item = fixture.debugElement.query((el) => el.name === 'agentos-exchange-item')

    expect(item.componentInstance.transferable()).toBe(value ?? false)
  })
})

describe('Exchange file list selection', () => {
  beforeEach(() => TestBed.configureTestingModule({ imports: [ExchangeFileListComponent] }))

  it('checks the rows of selectedPaths and emits a scope-qualified ref on toggle', () => {
    const fixture = TestBed.createComponent(ExchangeFileListComponent)
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.NAMESPACE)
    fixture.componentRef.setInput('selectable', true)
    fixture.componentRef.setInput('selectedPaths', new Set(['b.md']))
    fixture.componentRef.setInput('rows', [
      { path: 'a.md', filename: 'a.md', meta: '', icon: 'description' },
      { path: 'b.md', filename: 'b.md', meta: '', icon: 'description' },
    ])
    const toggled = jest.fn()
    fixture.componentInstance.selectionToggled.subscribe(toggled)
    fixture.detectChanges()
    const boxes = Array.from<HTMLInputElement>(fixture.nativeElement.querySelectorAll('input[type="checkbox"]'))
    expect(boxes.map((box) => box.checked)).toEqual([false, true])
    boxes[0]!.click()
    expect(toggled).toHaveBeenCalledWith({ scope: ExchangeFileEntryScopeEnum.NAMESPACE, path: 'a.md' })
  })

  it('does not make a missing (deleted) row selectable', () => {
    const fixture = TestBed.createComponent(ExchangeFileListComponent)
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
    fixture.componentRef.setInput('selectable', true)
    fixture.componentRef.setInput('rows', [
      { path: 'a.md', filename: 'a.md', meta: '', icon: 'description' },
      { path: 'gone.md', filename: 'gone.md', meta: '', icon: 'description', gitStatus: 'DELETED', missing: true },
    ])
    fixture.detectChanges()
    expect(fixture.nativeElement.querySelectorAll('input[type="checkbox"]')).toHaveLength(1)
  })

  it('offers no checkbox by default', () => {
    const fixture = TestBed.createComponent(ExchangeFileListComponent)
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
    fixture.componentRef.setInput('rows', [{ path: 'a.md', filename: 'a.md', meta: '', icon: 'description' }])
    fixture.detectChanges()
    expect(fixture.nativeElement.querySelector('input[type="checkbox"]')).toBeNull()
  })
})

describe('Exchange file list rename', () => {
  beforeEach(() => TestBed.configureTestingModule({ imports: [ExchangeFileListComponent] }))
  afterEach(() => TestBed.resetTestingModule())

  function setup(canWrite: boolean) {
    const fixture = TestBed.createComponent(ExchangeFileListComponent)
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.NAMESPACE)
    fixture.componentRef.setInput('canWrite', canWrite)
    fixture.componentRef.setInput('rows', [{ path: 'docs/a.md', filename: 'a.md', meta: '', icon: 'description' }])
    const renamed = jest.fn()
    fixture.componentInstance.renameRequested.subscribe(renamed)
    fixture.detectChanges()
    // The actions sit in the row's menu: open it, then look for the item in the overlay.
    fixture.nativeElement.querySelector('[data-track="ExchangeItem-menu_NAMESPACE:docs/a.md"]').click()
    fixture.detectChanges()
    const button = document.querySelector<HTMLButtonElement>('[data-track="ExchangeItem-rename_NAMESPACE:docs/a.md"]')
    return { button, renamed }
  }

  it('relays a rename with the scope-qualified file', () => {
    const { button, renamed } = setup(true)
    button!.click()
    expect(renamed).toHaveBeenCalledWith({ scope: ExchangeFileEntryScopeEnum.NAMESPACE, path: 'docs/a.md' })
  })

  it('offers no rename without write permission', () => {
    expect(setup(false).button).toBeNull()
  })
})

describe('Exchange file list zip archives', () => {
  beforeEach(() => TestBed.configureTestingModule({ imports: [ExchangeFileListComponent] }))
  afterEach(() => TestBed.resetTestingModule())

  const rows = [{ path: 'docs/report.zip', filename: 'report.zip', meta: '', icon: 'folder_zip' }]

  it('relays an extraction of a zip with the scope-qualified file', () => {
    const fixture = TestBed.createComponent(ExchangeFileListComponent)
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
    fixture.componentRef.setInput('canExtract', true)
    fixture.componentRef.setInput('rows', rows)
    const extracted = jest.fn()
    fixture.componentInstance.extractRequested.subscribe(extracted)
    fixture.detectChanges()
    fixture.nativeElement.querySelector('[data-track="ExchangeItem-menu_CASE:docs/report.zip"]').click()
    fixture.detectChanges()

    document.querySelector<HTMLButtonElement>('[data-track="ExchangeItem-extract_CASE:docs/report.zip"]')!.click()

    expect(extracted).toHaveBeenCalledWith({ scope: ExchangeFileEntryScopeEnum.CASE, path: 'docs/report.zip' })
  })

  it('offers no extraction by default', () => {
    const fixture = TestBed.createComponent(ExchangeFileListComponent)
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
    fixture.componentRef.setInput('rows', rows)
    fixture.detectChanges()
    fixture.nativeElement.querySelector('[data-track="ExchangeItem-menu_CASE:docs/report.zip"]').click()
    fixture.detectChanges()

    expect(document.querySelector('[data-track="ExchangeItem-extract_CASE:docs/report.zip"]')).toBeNull()
  })

  it('adds the archive to every ref of the rows inside it, and highlights only a file of the same archive', () => {
    const fixture = TestBed.createComponent(ExchangeFileListComponent)
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
    fixture.componentRef.setInput('archive', 'docs/report.zip')
    fixture.componentRef.setInput('rows', [{ path: 'sub/n.md', filename: 'n.md', meta: '', icon: 'description' }])
    const selected = jest.fn()
    const downloaded = jest.fn()
    fixture.componentInstance.fileSelected.subscribe(selected)
    fixture.componentInstance.downloadRequested.subscribe(downloaded)
    fixture.detectChanges()

    fixture.nativeElement.querySelector('.exchange-item__main').click()
    expect(selected).toHaveBeenCalledWith({
      scope: ExchangeFileEntryScopeEnum.CASE,
      path: 'sub/n.md',
      archive: 'docs/report.zip',
    })

    fixture.nativeElement.querySelector('[data-track="ExchangeItem-menu_CASE:sub/n.md"]').click()
    fixture.detectChanges()
    document.querySelector<HTMLButtonElement>('[data-track="ExchangeItem-download_CASE:sub/n.md"]')!.click()
    expect(downloaded).toHaveBeenCalledWith({
      scope: ExchangeFileEntryScopeEnum.CASE,
      path: 'sub/n.md',
      archive: 'docs/report.zip',
    })

    const isActive = () => fixture.nativeElement.querySelector('.exchange-item--active') !== null
    fixture.componentRef.setInput('activeFile', { scope: ExchangeFileEntryScopeEnum.CASE, path: 'sub/n.md' })
    fixture.detectChanges()
    expect(isActive()).toBe(false)
    fixture.componentRef.setInput('activeFile', {
      scope: ExchangeFileEntryScopeEnum.CASE,
      path: 'sub/n.md',
      archive: 'docs/report.zip',
    })
    fixture.detectChanges()
    expect(isActive()).toBe(true)
  })
})

describe('Exchange file Git indicators', () => {
  beforeEach(() => TestBed.configureTestingModule({ imports: [ExchangeFileListComponent] }))

  it('opens the diff from the Git indicator while the filename still previews the file', () => {
    const fixture = TestBed.createComponent(ExchangeFileListComponent)
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
    fixture.componentRef.setInput('rows', [
      { path: 'repo/src/test.ts', filename: 'test.ts', meta: '', icon: 'description', gitStatus: 'MODIFIED' },
    ])
    const diff = jest.fn()
    const preview = jest.fn()
    fixture.componentInstance.diffRequested.subscribe(diff)
    fixture.componentInstance.fileSelected.subscribe(preview)
    fixture.detectChanges()
    const indicator: HTMLButtonElement = fixture.nativeElement.querySelector('.exchange-item__git-status')
    expect(indicator.textContent?.trim()).toBe('M')
    expect(indicator.getAttribute('aria-label')).toContain('Modified: test.ts')
    indicator.click()
    expect(diff).toHaveBeenCalledWith({ scope: ExchangeFileEntryScopeEnum.CASE, path: 'repo/src/test.ts' })
    expect(preview).not.toHaveBeenCalled()
    fixture.nativeElement.querySelector('.exchange-item__main').click()
    expect(preview).toHaveBeenCalledTimes(1)
    fixture.componentRef.setInput('rows', [
      { path: 'repo/src/test.ts', filename: 'test.ts', meta: '', icon: 'description' },
    ])
    fixture.detectChanges()
    expect(fixture.nativeElement.querySelector('.exchange-item__git-status')).toBeNull()
  })

  it('routes a deleted row to its diff and offers no download or delete action', () => {
    const fixture = TestBed.createComponent(ExchangeFileListComponent)
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
    fixture.componentRef.setInput('canWrite', true)
    fixture.componentRef.setInput('rows', [
      { path: 'repo/gone.ts', filename: 'gone.ts', meta: '', icon: 'description', gitStatus: 'DELETED', missing: true },
    ])
    const diff = jest.fn()
    const preview = jest.fn()
    fixture.componentInstance.diffRequested.subscribe(diff)
    fixture.componentInstance.fileSelected.subscribe(preview)
    fixture.detectChanges()
    fixture.nativeElement.querySelector('.exchange-item__main').click()
    expect(diff).toHaveBeenCalledWith({ scope: ExchangeFileEntryScopeEnum.CASE, path: 'repo/gone.ts' })
    expect(preview).not.toHaveBeenCalled()
    expect(fixture.nativeElement.querySelector('.exchange-item__actions')).toBeNull()
    expect(fixture.nativeElement.querySelector('.exchange-item--missing')).not.toBeNull()
  })
})
