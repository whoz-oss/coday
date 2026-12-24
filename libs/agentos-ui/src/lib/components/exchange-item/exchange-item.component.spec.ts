import { fakeAsync, TestBed, tick } from '@angular/core/testing'
import { ExchangeFileEntryScopeEnum } from '@whoz-oss/agentos-api-client'
import { COPY_FEEDBACK_MS } from '../../services/clipboard.utils'
import { ExchangeFileRow, ExchangeItemComponent } from './exchange-item.component'

describe('ExchangeItemComponent actions menu', () => {
  const row: ExchangeFileRow = { path: 'docs/guide.md', filename: 'guide.md', meta: '', icon: 'description' }
  let writeText: jest.Mock

  beforeEach(() => {
    writeText = jest.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
    TestBed.configureTestingModule({ imports: [ExchangeItemComponent] })
  })
  afterEach(() => {
    Object.defineProperty(navigator, 'clipboard', { value: undefined, configurable: true })
    // Destroys the overlay container, so the menu panels do not leak between tests.
    TestBed.resetTestingModule()
  })

  function setup(
    inputs: {
      canWrite?: boolean
      canRename?: boolean
      movable?: boolean
      missing?: boolean
      path?: string
      filename?: string
      canExtract?: boolean
    } = {}
  ) {
    const fixture = TestBed.createComponent(ExchangeItemComponent)
    fixture.componentRef.setInput('row', {
      ...row,
      path: inputs.path ?? row.path,
      filename: inputs.filename ?? row.filename,
      missing: inputs.missing,
    })
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
    fixture.componentRef.setInput('canWrite', inputs.canWrite ?? false)
    fixture.componentRef.setInput('canRename', inputs.canRename ?? false)
    fixture.componentRef.setInput('movable', inputs.movable ?? false)
    fixture.componentRef.setInput('canExtract', inputs.canExtract ?? false)
    const emitted = {
      view: jest.fn(),
      download: jest.fn(),
      extract: jest.fn(),
      rename: jest.fn(),
      move: jest.fn(),
      delete: jest.fn(),
    }
    fixture.componentInstance.viewRequested.subscribe(emitted.view)
    fixture.componentInstance.downloadRequested.subscribe(emitted.download)
    fixture.componentInstance.extractRequested.subscribe(emitted.extract)
    fixture.componentInstance.renameRequested.subscribe(emitted.rename)
    fixture.componentInstance.moveRequested.subscribe(emitted.move)
    fixture.componentInstance.deleteRequested.subscribe(emitted.delete)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const trigger = () => el.querySelector<HTMLButtonElement>('[data-track="ExchangeItem-menu_CASE:docs/guide.md"]')
    const open = () => {
      trigger()!.click()
      fixture.detectChanges()
    }
    const items = () =>
      Array.from(document.querySelectorAll<HTMLElement>('.mat-mdc-menu-panel [role="menuitem"] > span')).map((s) =>
        s.textContent!.trim()
      )
    const item = (action: string) =>
      document.querySelector<HTMLButtonElement>(`[data-track="ExchangeItem-${action}_CASE:docs/guide.md"]`)
    return { fixture, el, trigger, open, items, item, emitted }
  }

  it('names the trigger after the file', () => {
    const { trigger } = setup()
    expect(trigger()?.getAttribute('aria-label')).toBe('Actions for guide.md')
  })

  it('offers copy and download to a reader, and nothing else', () => {
    const { open, items } = setup({ canWrite: false, canRename: true, movable: true })
    open()
    expect(items()).toEqual(['Copy relative path', 'Download'])
  })

  it('lists the actions of a writer in order, with Delete last', () => {
    const { open, items } = setup({ canWrite: true, canRename: true, movable: true })
    open()
    expect(items()).toEqual(['Copy relative path', 'Download', 'Rename', 'Move to folder…', 'Delete'])
  })

  it('hides Rename when the row cannot be renamed, and Move when it is not movable', () => {
    const { open, items } = setup({ canWrite: true, canRename: false, movable: false })
    open()
    expect(items()).toEqual(['Copy relative path', 'Download', 'Delete'])
  })

  it('renders no menu for a missing (deleted) row', () => {
    const { el, trigger } = setup({ canWrite: true, canRename: true, movable: true, missing: true })
    expect(trigger()).toBeNull()
    expect(el.querySelector('.exchange-item__actions')).toBeNull()
  })

  describe('extract', () => {
    const zip = { path: 'docs/report.zip', filename: 'report.zip' }

    function zipSetup(inputs: { canExtract?: boolean; missing?: boolean; filename?: string } = {}) {
      const ctx = setup({ ...zip, ...inputs })
      const trigger = ctx.el.querySelector<HTMLButtonElement>('[data-track="ExchangeItem-menu_CASE:docs/report.zip"]')
      const open = () => {
        trigger!.click()
        ctx.fixture.detectChanges()
      }
      return { ...ctx, trigger: () => trigger, open }
    }

    it('offers Extract right after Download on a zip file, named after the folder it creates', () => {
      const { open, items } = zipSetup({ canExtract: true })
      open()
      expect(items()).toEqual(['Copy relative path', 'Download', 'Extract to "report/"'])
    })

    it('offers Extract whatever the case of the extension', () => {
      const { open, items } = zipSetup({ canExtract: true, filename: 'Bundle.ZIP' })
      open()
      expect(items()).toContain('Extract to "Bundle/"')
    })

    it('offers no Extract without the right to, on another file, or on a missing row', () => {
      const reader = zipSetup({ canExtract: false })
      reader.open()
      expect(reader.items()).not.toContain('Extract to "report/"')

      const other = setup({ canExtract: true })
      other.open()
      expect(other.items().some((label) => label.startsWith('Extract'))).toBe(false)

      const missing = zipSetup({ canExtract: true, missing: true })
      expect(missing.trigger()).toBeNull()
    })

    it('emits extractRequested when Extract is chosen', () => {
      const { open, fixture, emitted } = zipSetup({ canExtract: true })
      open()
      document.querySelector<HTMLButtonElement>('[data-track="ExchangeItem-extract_CASE:docs/report.zip"]')!.click()
      fixture.detectChanges()
      expect(emitted.extract).toHaveBeenCalledTimes(1)
    })
  })

  it.each([
    ['download', 'download'],
    ['rename', 'rename'],
    ['move', 'move'],
    ['delete', 'delete'],
  ] as const)('emits %sRequested for its item without previewing the file', (action, output) => {
    const { open, item, emitted } = setup({ canWrite: true, canRename: true, movable: true })
    open()
    item(action)!.click()
    expect(emitted[output]).toHaveBeenCalledTimes(1)
    expect(emitted.view).not.toHaveBeenCalled()
  })

  it('opening the menu does not preview the file', () => {
    const { open, emitted } = setup()
    open()
    expect(emitted.view).not.toHaveBeenCalled()
  })

  it('marks Delete as dangerous', () => {
    const { open, item } = setup({ canWrite: true })
    open()
    expect(item('delete')?.getAttribute('data-variant')).toBe('danger')
  })

  it('has stable tracks on every item', () => {
    const { open, item } = setup({ canWrite: true, canRename: true, movable: true })
    open()
    for (const action of ['copyPath', 'download', 'rename', 'move', 'delete']) {
      expect(item(action)).not.toBeNull()
    }
  })
})

describe('ExchangeItemComponent copy relative path', () => {
  const row: ExchangeFileRow = { path: 'docs/api/guide.md', filename: 'guide.md', meta: '', icon: 'description' }
  let writeText: jest.Mock

  beforeEach(() => {
    writeText = jest.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
    TestBed.configureTestingModule({ imports: [ExchangeItemComponent] })
  })
  afterEach(() => {
    Object.defineProperty(navigator, 'clipboard', { value: undefined, configurable: true })
    TestBed.resetTestingModule()
  })

  function setup() {
    const fixture = TestBed.createComponent(ExchangeItemComponent)
    fixture.componentRef.setInput('row', row)
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.NAMESPACE)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const copy = () => {
      el.querySelector<HTMLButtonElement>('[data-track^="ExchangeItem-menu_"]')!.click()
      fixture.detectChanges()
      document.querySelector<HTMLButtonElement>('[data-track^="ExchangeItem-copyPath_"]')!.click()
    }
    const visible = () => el.querySelector('.exchange-item__copy-feedback')?.textContent?.trim() ?? null
    const live = () => el.querySelector('[aria-live="polite"]')!.textContent?.trim()
    return { fixture, el, copy, visible, live }
  }

  it('copies the row path, then shows "Path copied" visibly and in the live region for ~1.5 s', fakeAsync(() => {
    const { fixture, copy, visible, live } = setup()
    copy()
    tick(0)
    fixture.detectChanges()
    expect(writeText).toHaveBeenCalledWith('docs/api/guide.md')
    expect(visible()).toBe('Path copied')
    expect(live()).toBe('Path copied')

    tick(COPY_FEEDBACK_MS)
    fixture.detectChanges()
    expect(visible()).toBeNull()
    expect(live()).toBe('')
  }))

  it('shows "Copy failed" when the clipboard cannot be written', fakeAsync(() => {
    writeText.mockRejectedValue(new Error('denied'))
    // The legacy fallback is not available either.
    document.execCommand = jest.fn().mockReturnValue(false)
    const { fixture, copy, visible, live } = setup()
    copy()
    tick(0)
    fixture.detectChanges()
    expect(visible()).toBe('Copy failed')
    expect(live()).toBe('Copy failed')
    tick(COPY_FEEDBACK_MS)
  }))

  it('exposes the full file name as a tooltip on the row, as the visible name can be truncated', () => {
    const fixture = TestBed.createComponent(ExchangeItemComponent)
    fixture.componentRef.setInput('row', { ...row, filename: 'quarterly-report-final-version-2026-03-v12.xlsx' })
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.NAMESPACE)
    fixture.detectChanges()
    expect((fixture.nativeElement as HTMLElement).querySelector<HTMLButtonElement>('.exchange-item__main')?.title).toBe(
      'quarterly-report-final-version-2026-03-v12.xlsx'
    )
  })
})

describe('ExchangeItemComponent move', () => {
  const row: ExchangeFileRow = { path: 'docs/guide.md', filename: 'guide.md', meta: '', icon: 'description' }

  function setup(inputs: { canWrite?: boolean; movable?: boolean; missing?: boolean }) {
    TestBed.resetTestingModule()
    TestBed.configureTestingModule({ imports: [ExchangeItemComponent] })
    const fixture = TestBed.createComponent(ExchangeItemComponent)
    fixture.componentRef.setInput('row', { ...row, missing: inputs.missing })
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.CASE)
    fixture.componentRef.setInput('canWrite', inputs.canWrite ?? false)
    fixture.componentRef.setInput('movable', inputs.movable ?? false)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    return { row: el.querySelector<HTMLElement>('.exchange-item')! }
  }

  it('is draggable only with write permission, when movable, and not when deleted', () => {
    expect(setup({ canWrite: true, movable: true }).row.getAttribute('draggable')).toBe('true')
    expect(setup({ canWrite: false, movable: true }).row.hasAttribute('draggable')).toBe(false)
    expect(setup({ canWrite: true, movable: false }).row.hasAttribute('draggable')).toBe(false)
    expect(setup({ canWrite: true, movable: true, missing: true }).row.hasAttribute('draggable')).toBe(false)
  })
})

describe('ExchangeItemComponent move to another place (#2121)', () => {
  const row: ExchangeFileRow = { path: 'docs/guide.md', filename: 'guide.md', meta: '', icon: 'description' }

  afterEach(() => TestBed.resetTestingModule())

  function setup(inputs: { transferable?: boolean; canWrite?: boolean; missing?: boolean }) {
    // A test calls setup() several times: each call starts from a fresh TestBed.
    TestBed.resetTestingModule()
    TestBed.configureTestingModule({ imports: [ExchangeItemComponent] })
    const fixture = TestBed.createComponent(ExchangeItemComponent)
    fixture.componentRef.setInput('row', { ...row, missing: inputs.missing })
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.NAMESPACE)
    fixture.componentRef.setInput('canWrite', inputs.canWrite ?? false)
    if (inputs.transferable !== undefined) fixture.componentRef.setInput('transferable', inputs.transferable)
    const requested = jest.fn()
    fixture.componentInstance.transferRequested.subscribe(requested)
    fixture.detectChanges()
    const keys = () => (fixture.componentInstance['menuItems']() as Array<{ key: string }>).map((item) => item.key)
    return { fixture, keys, requested }
  }

  it('is offered when the host allows it, whatever the write right on the files', () => {
    expect(setup({ transferable: true }).keys()).toContain('transfer')
    expect(setup({ transferable: true, canWrite: true }).keys()).toContain('transfer')
  })

  it('is not offered by default, nor when the host does not allow it', () => {
    expect(setup({}).keys()).not.toContain('transfer')
    expect(setup({ transferable: false, canWrite: true }).keys()).not.toContain('transfer')
  })

  it('is not offered on a deleted row', () => {
    expect(setup({ transferable: true, missing: true }).keys()).not.toContain('transfer')
  })

  it('sits after Move to folder and before the Delete separator, so the destructive entry stays last', () => {
    const keys = setup({ transferable: true, canWrite: true }).keys()

    expect(keys.indexOf('transfer')).toBeLessThan(keys.indexOf('delete'))
    expect(keys.indexOf('transfer')).toBeLessThan(keys.indexOf('sep'))
  })

  it('asks the host to open the dialog', () => {
    const { fixture, requested } = setup({ transferable: true })

    fixture.componentInstance['onMenuAction']('transfer')

    expect(requested).toHaveBeenCalledTimes(1)
  })
})

describe('ExchangeItemComponent selection', () => {
  const row: ExchangeFileRow = { path: 'docs/guide.md', filename: 'guide.md', meta: '', icon: 'description' }

  function setup(override: Partial<ExchangeFileRow> = {}, selectable = true, selected = false) {
    TestBed.configureTestingModule({ imports: [ExchangeItemComponent] })
    const fixture = TestBed.createComponent(ExchangeItemComponent)
    fixture.componentRef.setInput('row', { ...row, ...override })
    fixture.componentRef.setInput('scope', ExchangeFileEntryScopeEnum.NAMESPACE)
    fixture.componentRef.setInput('selectable', selectable)
    fixture.componentRef.setInput('selected', selected)
    const toggled = jest.fn()
    const view = jest.fn()
    fixture.componentInstance.selectionToggled.subscribe(toggled)
    fixture.componentInstance.viewRequested.subscribe(view)
    fixture.detectChanges()
    const checkbox = () =>
      (fixture.nativeElement as HTMLElement).querySelector<HTMLInputElement>('input[type="checkbox"]')
    return { fixture, checkbox, toggled, view }
  }

  it('renders no checkbox unless selectable', () => {
    expect(setup({}, false).checkbox()).toBeNull()
  })

  it('renders a labelled checkbox that reflects `selected`', () => {
    const { checkbox } = setup({}, true, true)
    expect(checkbox()?.getAttribute('aria-label')).toBe('Select guide.md')
    expect(checkbox()?.checked).toBe(true)
  })

  it('emits selectionToggled without previewing the file', () => {
    const { checkbox, toggled, view } = setup()
    checkbox()!.click()
    expect(toggled).toHaveBeenCalledTimes(1)
    expect(view).not.toHaveBeenCalled()
  })

  it('never offers a checkbox on a missing (deleted) row', () => {
    expect(setup({ missing: true }).checkbox()).toBeNull()
  })
})
