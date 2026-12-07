import { TestBed } from '@angular/core/testing'
import { KebabMenuComponent, KebabMenuItem } from './kebab-menu.component'

const ITEMS: KebabMenuItem[] = [
  { key: 'rename', label: 'Rename', icon: 'edit', track: 'Menu-rename' },
  { key: 'sep', label: '', variant: 'separator' },
  { key: 'delete', label: 'Delete', icon: 'delete', variant: 'danger', track: 'Menu-delete' },
]

describe('KebabMenuComponent', () => {
  beforeEach(() => TestBed.configureTestingModule({ imports: [KebabMenuComponent] }))
  afterEach(() => TestBed.resetTestingModule())

  function setup(inputs: { label?: string; trackId?: string } = {}) {
    const fixture = TestBed.createComponent(KebabMenuComponent)
    fixture.componentRef.setInput('items', ITEMS)
    if (inputs.label) fixture.componentRef.setInput('label', inputs.label)
    if (inputs.trackId) fixture.componentRef.setInput('trackId', inputs.trackId)
    const selected: string[] = []
    fixture.componentInstance.itemSelected.subscribe((key) => selected.push(key))
    const closes: string[] = []
    fixture.componentInstance.closed.subscribe(() => closes.push('closed'))
    fixture.detectChanges()
    const trigger = () =>
      (fixture.nativeElement as HTMLElement).querySelector<HTMLButtonElement>('ds-icon-button button')!
    return { fixture, trigger, selected, closes }
  }

  it('names its trigger "More actions" by default', () => {
    const { trigger } = setup()
    expect(trigger().title).toBe('More actions')
    expect(trigger().getAttribute('aria-label')).toBe('More actions')
  })

  it('uses the given label as the title and accessible name of the trigger', () => {
    const { trigger } = setup({ label: 'Actions for guide.md' })
    expect(trigger().title).toBe('Actions for guide.md')
    expect(trigger().getAttribute('aria-label')).toBe('Actions for guide.md')
  })

  it('puts the track id on the trigger button', () => {
    const { trigger } = setup({ trackId: 'Menu-trigger' })
    expect(trigger().getAttribute('data-track')).toBe('Menu-trigger')
  })

  it('renders the items with their track and variant once opened', () => {
    const { fixture, trigger } = setup()
    trigger().click()
    fixture.detectChanges()
    const rename = document.querySelector('[data-track="Menu-rename"]')
    const del = document.querySelector('[data-track="Menu-delete"]')
    expect(rename?.textContent).toContain('Rename')
    expect(rename?.getAttribute('data-variant')).toBe('default')
    expect(del?.textContent).toContain('Delete')
    expect(del?.getAttribute('data-variant')).toBe('danger')
  })

  it('emits the key of the clicked item', () => {
    const { fixture, trigger, selected } = setup()
    trigger().click()
    fixture.detectChanges()
    document.querySelector<HTMLButtonElement>('[data-track="Menu-delete"]')!.click()
    expect(selected).toEqual(['delete'])
  })

  it('emits closed once the menu has closed', async () => {
    const { fixture, trigger, closes } = setup()
    trigger().click()
    fixture.detectChanges()
    expect(closes).toEqual([])

    document.querySelector<HTMLButtonElement>('[data-track="Menu-rename"]')!.click()
    fixture.detectChanges()
    await fixture.whenStable()

    expect(closes).toEqual(['closed'])
  })
})
