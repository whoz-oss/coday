import { ApplicationRef, ComponentRef, createComponent, EnvironmentInjector } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { KebabMenuItem } from '@whoz-oss/design-system'
import {
  DELETE_MESSAGE_TOOLTIP,
  MessageActionsComponent,
  RELOAD_TOOLTIP,
  RERUN_TOOLTIP,
  REWIND_TOOLTIP,
} from './message-actions.component'

describe('MessageActionsComponent', () => {
  function makeComponent(
    editable: boolean,
    rewindable = false,
    deletable = false,
    compact = false,
    detail: string | null = null
  ): ComponentRef<MessageActionsComponent> {
    const ref = createComponent(MessageActionsComponent, { environmentInjector: TestBed.inject(EnvironmentInjector) })
    TestBed.inject(ApplicationRef).attachView(ref.hostView)
    ref.setInput('text', 'Some message')
    ref.setInput('editable', editable)
    ref.setInput('rewindable', rewindable)
    ref.setInput('deletable', deletable)
    ref.setInput('compact', compact)
    ref.setInput('detail', detail)
    ref.changeDetectorRef.detectChanges()
    return ref
  }

  const host = (ref: ComponentRef<MessageActionsComponent>) => ref.location.nativeElement as HTMLElement
  const buttons = (ref: ComponentRef<MessageActionsComponent>) =>
    Array.from(host(ref).querySelectorAll('button')) as HTMLButtonElement[]

  afterEach(() => TestBed.resetTestingModule())

  it('offers the copy button alone when the message cannot be edited (agent messages, replies to a question)', () => {
    const ref = makeComponent(false)

    expect(buttons(ref)).toHaveLength(1)
    expect(buttons(ref)[0]!.title).toBe('Copy message')
  })

  it('adds reload then the pencil when the message can be edited, after the copy button', () => {
    const ref = makeComponent(true)

    expect(buttons(ref)).toHaveLength(3)
    expect(buttons(ref)[0]!.title).toBe('Copy message')
    expect(buttons(ref)[1]!.textContent).toContain('refresh')
    expect(buttons(ref)[2]!.textContent).toContain('edit')
  })

  it('says on the pencil that a re-run does not undo what the tools already did', () => {
    const ref = makeComponent(true)
    const tooltip = buttons(ref)[2]!.title

    expect(tooltip).toBe(RERUN_TOOLTIP)
    for (const word of ['files', 'commits', 'tickets', 'sub-cases']) expect(tooltip).toContain(word)
  })

  it('names the reload button, and says as much as the pencil about what a re-run does not undo', () => {
    const ref = makeComponent(true)
    const reload = buttons(ref)[1]!

    expect(reload.title).toBe(RELOAD_TOOLTIP)
    expect(reload.title.startsWith('Reload')).toBe(true)
    expect(reload.getAttribute('aria-label')).toBe(RELOAD_TOOLTIP)
    for (const word of ['files', 'commits', 'tickets', 'sub-cases']) expect(reload.title).toContain(word)
  })

  it('asks the host to open the editor when the pencil is clicked, and only that', () => {
    const ref = makeComponent(true)
    let edits = 0
    let reloads = 0
    ref.instance.editRequested.subscribe(() => edits++)
    ref.instance.reloadRequested.subscribe(() => reloads++)

    buttons(ref)[2]!.click()

    expect(edits).toBe(1)
    expect(reloads).toBe(0)
  })

  it('asks the host to run the message again when reload is clicked, and only that', () => {
    const ref = makeComponent(true)
    let edits = 0
    let reloads = 0
    ref.instance.editRequested.subscribe(() => edits++)
    ref.instance.reloadRequested.subscribe(() => reloads++)

    buttons(ref)[1]!.click()

    expect(reloads).toBe(1)
    expect(edits).toBe(0)
  })

  it('adds the rewind button last when the message can be rewound', () => {
    const ref = makeComponent(true, true)

    expect(buttons(ref)).toHaveLength(4)
    expect(buttons(ref)[3]!.textContent).toContain('history')
    expect(buttons(ref)[3]!.title).toBe(REWIND_TOOLTIP)
  })

  it('offers rewind even when the message cannot be edited', () => {
    const ref = makeComponent(false, true)

    expect(buttons(ref)).toHaveLength(2)
    expect(buttons(ref)[1]!.title).toBe(REWIND_TOOLTIP)
  })

  it('asks the host to rewind when the rewind button is clicked, and only that', () => {
    const ref = makeComponent(true, true)
    let rewinds = 0
    let edits = 0
    let reloads = 0
    ref.instance.rewindRequested.subscribe(() => rewinds++)
    ref.instance.editRequested.subscribe(() => edits++)
    ref.instance.reloadRequested.subscribe(() => reloads++)

    buttons(ref)[3]!.click()

    expect(rewinds).toBe(1)
    expect(edits).toBe(0)
    expect(reloads).toBe(0)
  })

  it('offers no delete button unless the message can be deleted', () => {
    const ref = makeComponent(true, true)

    expect(buttons(ref).some((button) => button.title === DELETE_MESSAGE_TOOLTIP)).toBe(false)
  })

  it('adds the delete button last when the message can be deleted, even when it can be neither edited nor rewound', () => {
    const ref = makeComponent(false, false, true)

    expect(buttons(ref)).toHaveLength(2)
    expect(buttons(ref)[1]!.textContent).toContain('delete')
    expect(buttons(ref)[1]!.title).toBe(DELETE_MESSAGE_TOOLTIP)
  })

  it('puts the delete button after the rewind button', () => {
    const ref = makeComponent(true, true, true)

    expect(buttons(ref)).toHaveLength(5)
    expect(buttons(ref)[3]!.title).toBe(REWIND_TOOLTIP)
    expect(buttons(ref)[4]!.title).toBe(DELETE_MESSAGE_TOOLTIP)
  })

  it('asks the host to delete the message when the delete button is clicked, and only that', () => {
    const ref = makeComponent(true, true, true)
    let deletes = 0
    let rewinds = 0
    let edits = 0
    ref.instance.deleteRequested.subscribe(() => deletes++)
    ref.instance.rewindRequested.subscribe(() => rewinds++)
    ref.instance.editRequested.subscribe(() => edits++)

    buttons(ref)[4]!.click()

    expect(deletes).toBe(1)
    expect(rewinds).toBe(0)
    expect(edits).toBe(0)
  })

  it('offers neither a fork nor a speaker', () => {
    const icons = Array.from(host(makeComponent(true)).querySelectorAll('mat-icon')).map((icon) => icon.textContent)

    expect(icons).toEqual(['content_copy', 'refresh', 'edit'])
  })

  it('ignores the detail outside the compact mode: the buttons are the same', () => {
    const ref = makeComponent(true, true, true, false, 'anthropic · claude')

    expect(host(ref).querySelector('ds-kebab-menu')).toBeNull()
    expect(buttons(ref)).toHaveLength(5)
    expect(host(ref).textContent).not.toContain('claude')
  })

  describe('compact', () => {
    const keysOf = (ref: ComponentRef<MessageActionsComponent>): string[] =>
      (ref.instance['menuItems']() as KebabMenuItem[]).map((item) => item.key)

    afterEach(() => {
      Reflect.deleteProperty(navigator, 'clipboard')
    })

    it('is one kebab menu, with no standalone copy button nor icon button outside of it', () => {
      const ref = makeComponent(true, true, true, true)
      const menu = host(ref).querySelectorAll('ds-kebab-menu')

      expect(menu).toHaveLength(1)
      expect(host(ref).querySelector('ds-copy-button')).toBeNull()
      const iconButtons = Array.from(host(ref).querySelectorAll('.ds-icon-button'))
      expect(iconButtons.every((button) => menu[0]!.contains(button))).toBe(true)
      expect(iconButtons).toHaveLength(1)
    })

    it('names its trigger "Message actions"', () => {
      const ref = makeComponent(false, false, false, true)
      const trigger = host(ref).querySelector<HTMLButtonElement>('ds-kebab-menu ds-icon-button button')!

      expect(trigger.title).toBe('Message actions')
    })

    it('offers copy alone when nothing else applies', () => {
      expect(keysOf(makeComponent(false, false, false, true))).toEqual(['copy'])
    })

    it('follows the flags, in the order of the buttons', () => {
      expect(keysOf(makeComponent(true, false, false, true))).toEqual(['copy', 'reload', 'edit'])
      expect(keysOf(makeComponent(false, true, false, true))).toEqual(['copy', 'rewind'])
      expect(keysOf(makeComponent(false, false, true, true))).toEqual(['copy', 'delete'])
      expect(keysOf(makeComponent(true, true, true, true))).toEqual(['copy', 'reload', 'edit', 'rewind', 'delete'])
    })

    it('marks delete as dangerous, and gives the actions their automation ids', () => {
      const items = makeComponent(true, true, true, true).instance['menuItems']() as KebabMenuItem[]

      expect(items.find((item) => item.key === 'delete')?.variant).toBe('danger')
      expect(items.find((item) => item.key === 'rewind')?.label).toBe(REWIND_TOOLTIP)
      expect(items.map((item) => item.track)).toEqual([
        undefined,
        'CaseChat-reloadMessage',
        'CaseChat-editMessage',
        'CaseChat-rewindMessage',
        'CaseChat-deleteMessage',
      ])
    })

    it('starts with the detail, disabled, then a separator', () => {
      const ref = makeComponent(false, false, true, true, 'anthropic · claude-opus')
      const items = ref.instance['menuItems']() as KebabMenuItem[]

      expect(items[0]).toEqual({
        key: 'detail',
        label: 'anthropic · claude-opus',
        icon: 'smart_toy',
        disabled: true,
      })
      expect(items[1]?.variant).toBe('separator')
      expect(items.slice(2).map((item) => item.key)).toEqual(['copy', 'delete'])
    })

    it('has neither detail nor separator without a detail', () => {
      const ref = makeComponent(false, false, true, true, null)

      expect(keysOf(ref)).not.toContain('detail')
      expect(keysOf(ref)).not.toContain('sep-detail')
    })

    it.each([
      ['reload', 'reloadRequested'],
      ['edit', 'editRequested'],
      ['rewind', 'rewindRequested'],
      ['delete', 'deleteRequested'],
    ] as const)('emits %s, and only that', (key, output) => {
      const ref = makeComponent(true, true, true, true)
      const emitted: string[] = []
      for (const name of ['reloadRequested', 'editRequested', 'rewindRequested', 'deleteRequested'] as const) {
        ref.instance[name].subscribe(() => emitted.push(name))
      }

      ref.instance['onMenuAction'](key)

      expect(emitted).toEqual([output])
    })

    it('emits nothing for the detail', () => {
      const ref = makeComponent(true, true, true, true, 'anthropic · claude-opus')
      let emitted = 0
      for (const name of ['reloadRequested', 'editRequested', 'rewindRequested', 'deleteRequested'] as const) {
        ref.instance[name].subscribe(() => emitted++)
      }

      ref.instance['onMenuAction']('detail')

      expect(emitted).toBe(0)
    })

    it('emits the matching output when its item is clicked in the opened menu', () => {
      const ref = makeComponent(true, true, true, true)
      let deletes = 0
      let rewinds = 0
      ref.instance.deleteRequested.subscribe(() => deletes++)
      ref.instance.rewindRequested.subscribe(() => rewinds++)

      host(ref).querySelector<HTMLButtonElement>('ds-kebab-menu ds-icon-button button')!.click()
      ref.changeDetectorRef.detectChanges()
      document.querySelector<HTMLButtonElement>('[data-track="CaseChat-deleteMessage"]')!.click()

      expect(deletes).toBe(1)
      expect(rewinds).toBe(0)
    })

    it('copies the text to the clipboard, then says Copied', async () => {
      const writeText = jest.fn().mockResolvedValue(undefined)
      Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
      const ref = makeComponent(false, false, false, true)
      const status = () => host(ref).querySelector('[role="status"]')
      expect(status()).toBeNull()

      ref.instance['onMenuAction']('copy')
      for (let i = 0; i < 5; i++) await Promise.resolve()
      ref.changeDetectorRef.detectChanges()

      expect(writeText).toHaveBeenCalledWith('Some message')
      expect(status()?.textContent?.trim()).toBe('Copied')
      ref.destroy()
    })
  })
})
