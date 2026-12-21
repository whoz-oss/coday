import { ApplicationRef, ComponentRef, createComponent, EnvironmentInjector } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ExchangeFileEntryScopeEnum, PROJECT_SCOPE } from '@whoz-oss/agentos-api-client'
import { FileChipComponent } from './file-chip.component'

describe('FileChipComponent', () => {
  function makeComponent(inputs: Record<string, unknown>): ComponentRef<FileChipComponent> {
    const ref = createComponent(FileChipComponent, { environmentInjector: TestBed.inject(EnvironmentInjector) })
    TestBed.inject(ApplicationRef).attachView(ref.hostView)
    for (const [name, value] of Object.entries(inputs)) ref.setInput(name, value)
    ref.changeDetectorRef.detectChanges()
    return ref
  }

  const host = (ref: ComponentRef<FileChipComponent>) => ref.location.nativeElement as HTMLElement

  afterEach(() => TestBed.resetTestingModule())

  it('shows the icon, the name, the kind and the exchange of a file of the case', () => {
    const ref = makeComponent({ name: 'todo.md', path: 'notes/todo.md', scope: ExchangeFileEntryScopeEnum.CASE })

    expect(host(ref).querySelector('.file-chip__icon')?.textContent).toContain('description')
    expect(host(ref).querySelector('.file-chip__name')?.textContent).toContain('todo.md')
    expect(host(ref).querySelector('.file-chip__kind')?.textContent).toContain('MD')
    expect(host(ref).querySelector('.file-chip__badge')?.textContent).toContain('case')
  })

  it('has the icon of the namespace for a file of the namespace', () => {
    const ref = makeComponent({
      name: 'readme.md',
      path: 'docs/readme.md',
      scope: ExchangeFileEntryScopeEnum.NAMESPACE,
    })

    expect(host(ref).querySelector('.file-chip__icon')?.textContent).toContain('folder_shared')
    expect(host(ref).querySelector('.file-chip__badge')?.textContent).toContain('namespace')
  })

  it('names the project, not the namespace, for a file the agent wrote in the project (#2121)', () => {
    const ref = makeComponent({ name: 'MEMORY.md', path: 'MEMORY.md', scope: PROJECT_SCOPE })

    expect(host(ref).querySelector('.file-chip__badge')?.textContent).toContain('project')
    expect(host(ref).querySelector('.file-chip__name')?.getAttribute('title')).toBe('project:MEMORY.md')
  })

  it('gives the scope-qualified path as the title of the name, the name when it has no path', () => {
    const withPath = makeComponent({
      name: 'readme.md',
      path: 'docs/readme.md',
      scope: ExchangeFileEntryScopeEnum.NAMESPACE,
    })
    const withoutPath = makeComponent({ name: 'a.pdf', scope: ExchangeFileEntryScopeEnum.CASE })

    expect(host(withPath).querySelector('.file-chip__name')?.getAttribute('title')).toBe('namespace:docs/readme.md')
    expect(host(withoutPath).querySelector('.file-chip__name')?.getAttribute('title')).toBe('case:a.pdf')
  })

  it('cuts a long name in the middle and keeps the whole one in the title', () => {
    const name = 'a-very-long-file-name-that-never-ends-2026.pdf'
    const ref = makeComponent({ name, scope: ExchangeFileEntryScopeEnum.CASE })
    const shown = host(ref).querySelector('.file-chip__name')!

    expect(shown.textContent).toContain('…')
    expect(shown.textContent!.trim().endsWith('2026.pdf')).toBe(true)
    expect(shown.getAttribute('title')).toBe(`case:${name}`)
  })

  it('is read-only by default: no button', () => {
    const ref = makeComponent({ name: 'a.pdf', scope: ExchangeFileEntryScopeEnum.CASE })

    expect(host(ref).querySelector('button')).toBeNull()
    expect(host(ref).querySelector('.file-chip--readonly')).not.toBeNull()
  })

  it('ends with a remove button when removable, which emits removed', () => {
    const ref = makeComponent({ name: 'a.pdf', scope: ExchangeFileEntryScopeEnum.CASE, removable: true })
    const removed = jest.fn()
    ref.instance.removed.subscribe(removed)
    const button = host(ref).querySelector<HTMLButtonElement>('button')!

    expect(button.title).toBe('Remove a.pdf')
    expect(host(ref).querySelector('.file-chip--readonly')).toBeNull()
    button.click()

    expect(removed).toHaveBeenCalledTimes(1)
  })

  it('lets the host name what the end button does: another icon and verb, the same event', () => {
    const ref = makeComponent({
      name: 'a.pdf',
      scope: ExchangeFileEntryScopeEnum.CASE,
      removable: true,
      removeIcon: 'delete',
      removeLabel: 'Delete',
    })
    const removed = jest.fn()
    ref.instance.removed.subscribe(removed)
    const button = host(ref).querySelector<HTMLButtonElement>('button')!

    expect(button.title).toBe('Delete a.pdf')
    expect(button.textContent).toContain('delete')
    button.click()

    expect(removed).toHaveBeenCalledTimes(1)
  })

  it('disables its remove button when disabled', () => {
    const ref = makeComponent({
      name: 'a.pdf',
      scope: ExchangeFileEntryScopeEnum.CASE,
      removable: true,
      disabled: true,
    })

    expect(host(ref).querySelector<HTMLButtonElement>('button')!.disabled).toBe(true)
  })

  describe('openable', () => {
    it('has no open button by default', () => {
      const ref = makeComponent({ name: 'a.pdf', scope: ExchangeFileEntryScopeEnum.CASE })

      expect(host(ref).querySelector('.file-chip__open')).toBeNull()
    })

    it('wraps the icon, the name, the kind and the badge in one labelled button that emits opened', () => {
      const ref = makeComponent({
        name: 'todo.md',
        path: 'notes/todo.md',
        scope: ExchangeFileEntryScopeEnum.CASE,
        openable: true,
      })
      const opened = jest.fn()
      ref.instance.opened.subscribe(opened)
      const buttons = host(ref).querySelectorAll<HTMLButtonElement>('button')
      const open = host(ref).querySelector<HTMLButtonElement>('button.file-chip__open')!

      expect(buttons).toHaveLength(1)
      expect(open.type).toBe('button')
      expect(open.getAttribute('aria-label')).toBe('Open case:notes/todo.md in the files panel')
      expect(open.title).toBe('Open case:notes/todo.md in the files panel')
      expect(open.querySelector('.file-chip__icon')).not.toBeNull()
      expect(open.querySelector('.file-chip__name')?.getAttribute('title')).toBe('case:notes/todo.md')
      expect(open.querySelector('.file-chip__kind')).not.toBeNull()
      expect(open.querySelector('.file-chip__badge')).not.toBeNull()

      open.click()

      expect(opened).toHaveBeenCalledTimes(1)
    })

    it('labels the open button with the namespace for a file of the namespace', () => {
      const ref = makeComponent({
        name: 'readme.md',
        path: 'docs/readme.md',
        scope: ExchangeFileEntryScopeEnum.NAMESPACE,
        openable: true,
      })

      expect(host(ref).querySelector('.file-chip__open')?.getAttribute('aria-label')).toBe(
        'Open namespace:docs/readme.md in the files panel'
      )
    })

    it('keeps the remove button outside the open button, and removing does not open', () => {
      const ref = makeComponent({
        name: 'a.pdf',
        scope: ExchangeFileEntryScopeEnum.CASE,
        openable: true,
        removable: true,
      })
      const opened = jest.fn()
      const removed = jest.fn()
      ref.instance.opened.subscribe(opened)
      ref.instance.removed.subscribe(removed)
      const remove = host(ref).querySelector<HTMLButtonElement>('button[title="Remove a.pdf"]')!

      expect(host(ref).querySelectorAll('button')).toHaveLength(2)
      expect(host(ref).querySelector('.file-chip__open')!.contains(remove)).toBe(false)

      remove.click()

      expect(removed).toHaveBeenCalledTimes(1)
      expect(opened).not.toHaveBeenCalled()
    })
  })
})
