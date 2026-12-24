import { TestBed } from '@angular/core/testing'
import { KebabMenuAppearance, KebabMenuComponent, KebabMenuItem } from './kebab-menu.component'

const ITEMS: KebabMenuItem[] = [
  { key: 'rename', label: 'Rename', icon: 'edit', track: 'Menu-rename' },
  { key: 'sep', label: '', variant: 'separator' },
  { key: 'delete', label: 'Delete', icon: 'delete', variant: 'danger', track: 'Menu-delete' },
]

describe('KebabMenuComponent', () => {
  beforeEach(() => TestBed.configureTestingModule({ imports: [KebabMenuComponent] }))
  afterEach(() => TestBed.resetTestingModule())

  function setup(
    inputs: { label?: string; trackId?: string; appearance?: KebabMenuAppearance; items?: KebabMenuItem[] } = {}
  ) {
    const fixture = TestBed.createComponent(KebabMenuComponent)
    fixture.componentRef.setInput('items', inputs.items ?? ITEMS)
    if (inputs.label) fixture.componentRef.setInput('label', inputs.label)
    if (inputs.trackId) fixture.componentRef.setInput('trackId', inputs.trackId)
    if (inputs.appearance) fixture.componentRef.setInput('appearance', inputs.appearance)
    const selected: string[] = []
    fixture.componentInstance.itemSelected.subscribe((key) => selected.push(key))
    const closes: string[] = []
    fixture.componentInstance.closed.subscribe(() => closes.push('closed'))
    fixture.detectChanges()
    const trigger = () =>
      (fixture.nativeElement as HTMLElement).querySelector<HTMLButtonElement>('button.ds-icon-button')!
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

  it('puts the shared ds-menu-panel class on the panel', () => {
    const { fixture, trigger } = setup()
    trigger().click()
    fixture.detectChanges()
    expect(document.querySelector('.mat-mdc-menu-panel')!.classList).toContain('ds-menu-panel')
  })

  it('fills the icon of an item flagged iconFilled, and only that one', () => {
    const { fixture, trigger } = setup({
      items: [
        { key: 'unstar', label: 'Remove from favorites', icon: 'star', iconFilled: true, track: 'Menu-unstar' },
        { key: 'rename', label: 'Rename', icon: 'edit', track: 'Menu-rename' },
      ],
    })
    trigger().click()
    fixture.detectChanges()
    const iconOf = (track: string) => document.querySelector(`[data-track="${track}"] mat-icon`)!
    expect(iconOf('Menu-unstar').classList).toContain('ds-icon--filled')
    expect(iconOf('Menu-rename').classList).not.toContain('ds-icon--filled')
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

  it('renders a medium native icon button by default', () => {
    const { fixture, trigger } = setup()
    const host = fixture.nativeElement as HTMLElement
    expect(trigger().classList).toContain('ds-icon-button--md')
    expect(host.querySelector('ds-icon-button')).toBeNull()
    expect(host.querySelector('[mat-icon-button]')).toBeNull()
  })

  describe('inline appearance', () => {
    it('renders a small native icon button and no Material icon button', () => {
      const { fixture, trigger } = setup({ appearance: 'inline' })
      const host = fixture.nativeElement as HTMLElement
      expect(trigger()).not.toBeNull()
      expect(trigger().classList).toContain('ds-icon-button--sm')
      expect(host.querySelector('ds-icon-button')).toBeNull()
      expect(host.querySelector('[mat-icon-button]')).toBeNull()
      expect(host.querySelector('.mat-mdc-icon-button')).toBeNull()
    })

    it('names its trigger "More actions" by default', () => {
      const { trigger } = setup({ appearance: 'inline' })
      expect(trigger().title).toBe('More actions')
      expect(trigger().getAttribute('aria-label')).toBe('More actions')
    })

    it('uses the given label as the title and accessible name of the trigger', () => {
      const { trigger } = setup({ appearance: 'inline', label: 'Actions for guide.md' })
      expect(trigger().title).toBe('Actions for guide.md')
      expect(trigger().getAttribute('aria-label')).toBe('Actions for guide.md')
    })

    it('puts the track id on the trigger button', () => {
      const { trigger } = setup({ appearance: 'inline', trackId: 'Menu-trigger' })
      expect(trigger().getAttribute('data-track')).toBe('Menu-trigger')
    })

    it('opens the menu on click and flags the trigger as expanded', () => {
      const { fixture, trigger } = setup({ appearance: 'inline' })
      expect(trigger().getAttribute('aria-expanded')).not.toBe('true')
      trigger().click()
      fixture.detectChanges()
      expect(document.querySelector('[data-track="Menu-rename"]')).not.toBeNull()
      expect(document.querySelector('[data-track="Menu-delete"]')).not.toBeNull()
      expect(trigger().getAttribute('aria-expanded')).toBe('true')
    })

    it('emits the key of the clicked item, then closed once', async () => {
      const { fixture, trigger, selected, closes } = setup({ appearance: 'inline' })
      trigger().click()
      fixture.detectChanges()
      document.querySelector<HTMLButtonElement>('[data-track="Menu-delete"]')!.click()
      fixture.detectChanges()
      await fixture.whenStable()
      expect(selected).toEqual(['delete'])
      expect(closes).toEqual(['closed'])
    })
  })
})
