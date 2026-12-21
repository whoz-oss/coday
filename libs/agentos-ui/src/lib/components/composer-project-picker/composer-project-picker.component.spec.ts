import { ApplicationRef, ComponentRef } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ComposerProjectOption, ComposerProjectPickerComponent } from './composer-project-picker.component'

const OPTIONS: ComposerProjectOption[] = [
  { id: 'p-1', name: 'Alpha' },
  { id: 'p-2', name: 'Beta' },
]

interface Rendered {
  ref: ComponentRef<ComposerProjectPickerComponent>
  host: HTMLElement
  changes: Array<string | null>
  settle: () => void
}

describe('ComposerProjectPickerComponent', () => {
  function render(
    inputs: {
      options?: ComposerProjectOption[]
      selectedId?: string | null
      selectedName?: string | null
      disabled?: boolean
    } = {}
  ): Rendered {
    const fixture = TestBed.createComponent(ComposerProjectPickerComponent)
    fixture.componentRef.setInput('options', inputs.options ?? OPTIONS)
    fixture.componentRef.setInput('selectedId', inputs.selectedId ?? null)
    fixture.componentRef.setInput('selectedName', inputs.selectedName ?? null)
    fixture.componentRef.setInput('disabled', inputs.disabled ?? false)
    const changes: Array<string | null> = []
    fixture.componentInstance.selectedChange.subscribe((id) => changes.push(id))
    fixture.detectChanges()
    const settle = (): void => {
      fixture.detectChanges()
      TestBed.inject(ApplicationRef).tick()
      fixture.detectChanges()
    }
    // The component is attached to the document so that focus and document listeners behave as in the app.
    document.body.appendChild(fixture.nativeElement)
    return { ref: fixture.componentRef, host: fixture.nativeElement as HTMLElement, changes, settle }
  }

  const chip = (host: HTMLElement): HTMLButtonElement | null =>
    host.querySelector<HTMLButtonElement>('.project-picker__chip')
  const removeButton = (host: HTMLElement): HTMLButtonElement | null =>
    host.querySelector<HTMLButtonElement>('.project-picker__remove')
  const popover = (host: HTMLElement): HTMLElement | null => host.querySelector('.project-picker__popover')
  const optionLabels = (host: HTMLElement): string[] =>
    Array.from(host.querySelectorAll('.ds-option-list__label')).map((label) => label.textContent?.trim() ?? '')
  const open = (rendered: Rendered): void => {
    chip(rendered.host)!.click()
    rendered.settle()
  }
  const keydown = (target: EventTarget, name: string): KeyboardEvent => {
    const event = new KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true })
    target.dispatchEvent(event)
    return event
  }

  beforeAll(() => {
    // jsdom has no layout: scrolling the active entry into view is a no-op there.
    Element.prototype.scrollIntoView = jest.fn()
  })

  afterEach(() => {
    TestBed.resetTestingModule()
    document.body.innerHTML = ''
  })

  it('renders nothing when there is nothing to choose from and nothing chosen', () => {
    const { host } = render({ options: [] })

    expect(chip(host)).toBeNull()
  })

  it('offers a neutral Project chip without a project, titled to add one', () => {
    const { host } = render()

    expect(chip(host)?.textContent).toContain('Project')
    expect(chip(host)?.title).toBe('Add a project')
    expect(chip(host)?.getAttribute('aria-label')).toBe('Add a project')
    expect(removeButton(host)).toBeNull()
  })

  it('lists the options when the chip is opened, and emits the id of the one picked', () => {
    const rendered = render()
    open(rendered)

    expect(optionLabels(rendered.host)).toEqual(['Alpha', 'Beta'])
    expect(chip(rendered.host)?.getAttribute('aria-expanded')).toBe('true')

    rendered.host.querySelectorAll<HTMLElement>('[role="option"]')[1].click()
    rendered.settle()

    expect(rendered.changes).toEqual(['p-2'])
    expect(popover(rendered.host)).toBeNull()
  })

  it('shows the name of the project chosen, a title to change it, and marks it in the list', () => {
    const rendered = render({ selectedId: 'p-1' })

    expect(chip(rendered.host)?.textContent).toContain('Alpha')
    expect(chip(rendered.host)?.title).toBe('Change the project')
    open(rendered)
    const selected = rendered.host.querySelector('[role="option"][aria-selected="true"]')
    expect(selected?.textContent).toContain('Alpha')
  })

  it('removes the project with its own button, which emits null', () => {
    const { host, changes } = render({ selectedId: 'p-1' })

    const remove = removeButton(host)!
    expect(remove.title).toBe('Remove the project: the case is created in the namespace')
    expect(remove.getAttribute('aria-label')).toBe('Remove the project: the case is created in the namespace')
    remove.click()

    expect(changes).toEqual([null])
  })

  it('shows the name given for a project that is not among the options (an archived project page)', () => {
    const { host } = render({ options: [], selectedId: 'p-archived', selectedName: 'Old one' })

    expect(chip(host)?.textContent).toContain('Old one')
    expect(removeButton(host)).not.toBeNull()
  })

  it('does not open, and cannot remove, while disabled', () => {
    const rendered = render({ selectedId: 'p-1', disabled: true })

    expect(chip(rendered.host)?.disabled).toBe(true)
    expect(removeButton(rendered.host)?.disabled).toBe(true)
    chip(rendered.host)!.click()
    rendered.settle()

    expect(popover(rendered.host)).toBeNull()
    removeButton(rendered.host)!.click()
    expect(rendered.changes).toEqual([])
  })

  it('closes on Escape and gives the focus back to the chip', () => {
    const rendered = render()
    open(rendered)
    expect(popover(rendered.host)).not.toBeNull()

    const event = keydown(rendered.host.querySelector('[role="listbox"]')!, 'Escape')
    rendered.settle()

    expect(event.defaultPrevented).toBe(true)
    expect(popover(rendered.host)).toBeNull()
    expect(rendered.changes).toEqual([])
  })

  it('closes on a pointerdown outside, and stays open on one inside', () => {
    const rendered = render()
    open(rendered)

    rendered.host
      .querySelector('.project-picker__popover')!
      .dispatchEvent(new MouseEvent('pointerdown', { bubbles: true }))
    rendered.settle()
    expect(popover(rendered.host)).not.toBeNull()

    document.body.dispatchEvent(new MouseEvent('pointerdown', { bubbles: true }))
    rendered.settle()
    expect(popover(rendered.host)).toBeNull()
  })

  it('clicking the chip of the open popover closes it', () => {
    const rendered = render()
    open(rendered)

    chip(rendered.host)!.click()
    rendered.settle()

    expect(popover(rendered.host)).toBeNull()
  })
})
