import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { MemberAvatar, MemberRoleOption, MemberRowComponent } from './member-row.component'

const ROLES: MemberRoleOption[] = [
  { value: 'MEMBER', label: 'Member' },
  { value: 'ADMIN', label: 'Admin' },
]

@Component({
  imports: [MemberRowComponent],
  template: `
    <ds-member-row
      [label]="label()"
      [detail]="detail()"
      [detailTitle]="detailTitle()"
      [note]="note()"
      [value]="value()"
      [options]="options()"
      [roleLabel]="roleLabel()"
      [removable]="removable()"
      [removeLabel]="removeLabel()"
      [avatar]="avatar()"
      [variant]="variant()"
      (valueChange)="changed.push($event)"
      (removed)="removals = removals + 1"
    />
  `,
})
class HostComponent {
  readonly label = signal('Ada Lovelace')
  readonly detail = signal('')
  readonly detailTitle = signal('')
  readonly note = signal('')
  readonly value = signal('MEMBER')
  readonly options = signal<MemberRoleOption[]>(ROLES)
  readonly roleLabel = signal('')
  readonly removable = signal(true)
  readonly removeLabel = signal('')
  readonly avatar = signal<MemberAvatar | null>(null)
  readonly variant = signal<'card' | 'flat'>('card')
  readonly changed: string[] = []
  removals = 0
}

describe('MemberRowComponent', () => {
  function setup() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const query = <T extends HTMLElement>(selector: string) => el.querySelector<T>(selector)
    return { fixture, host: fixture.componentInstance, el, query }
  }

  afterEach(() => TestBed.resetTestingModule())

  describe('variant', () => {
    it('is a card by default, flat on request', () => {
      const { fixture, host, query } = setup()
      expect(query('.ds-member')!.classList).not.toContain('ds-member--flat')

      host.variant.set('flat')
      fixture.detectChanges()

      expect(query('.ds-member')!.classList).toContain('ds-member--flat')
    })
  })

  describe('role', () => {
    it('renders a select with the options, named after the member, and emits the new value', () => {
      const { fixture, host, query } = setup()
      host.value.set('ADMIN')
      fixture.detectChanges()
      const select = query<HTMLSelectElement>('select')!

      expect(select.getAttribute('aria-label')).toBe('Role of Ada Lovelace')
      expect(Array.from(select.options).map((o) => o.value)).toEqual(['MEMBER', 'ADMIN'])
      expect(select.value).toBe('ADMIN')

      select.value = 'MEMBER'
      select.dispatchEvent(new Event('change'))

      expect(host.changed).toEqual(['MEMBER'])
    })

    it('shows a read-only role as a neutral tag, with no select, when there are no options', () => {
      const { fixture, host, query } = setup()
      host.options.set([])
      host.roleLabel.set('admin')
      fixture.detectChanges()

      expect(query('select')).toBeNull()
      expect(query('ds-tag.ds-member__role-label')!.textContent?.trim()).toBe('admin')
      expect(query('ds-tag')!.classList).toContain('tag--neutral')
    })

    it('shows neither a select nor a tag without options and without a role label', () => {
      const { fixture, host, query } = setup()
      host.options.set([])
      fixture.detectChanges()

      expect(query('select')).toBeNull()
      expect(query('ds-tag')).toBeNull()
    })
  })

  describe('removal', () => {
    it('emits removed from a button named after the member', () => {
      const { host, query } = setup()
      const button = query<HTMLButtonElement>('.ds-member__remove')!

      expect(button.getAttribute('aria-label')).toBe('Remove Ada Lovelace')
      button.click()

      expect(host.removals).toBe(1)
    })

    it('has no remove button when it is not removable', () => {
      const { fixture, host, query } = setup()
      host.removable.set(false)
      fixture.detectChanges()

      expect(query('.ds-member__remove')).toBeNull()
    })

    it('names the remove button with removeLabel when given', () => {
      const { fixture, host, query } = setup()
      host.removeLabel.set('Remove Archay')
      fixture.detectChanges()

      expect(query('.ds-member__remove')!.getAttribute('aria-label')).toBe('Remove Archay')
    })
  })

  describe('avatar', () => {
    it('has no avatar frame without avatar', () => {
      const { query } = setup()

      expect(query('.ds-member__avatar')).toBeNull()
    })

    it('frames a person in their colour, with the initials in a ds-avatar', () => {
      const { fixture, host, query } = setup()
      host.avatar.set({ kind: 'person', src: null, initials: 'AL', hue: 120 })
      fixture.detectChanges()
      const frame = query('.ds-member__avatar')!

      expect(frame.getAttribute('aria-hidden')).toBe('true')
      expect(frame.classList).not.toContain('ds-member__avatar--agent')
      expect(frame.style.getPropertyValue('--ds-member-hue')).toBe('120')
      expect(frame.querySelector('ds-avatar')!.textContent?.trim()).toBe('AL')
    })

    it('shows a robot glyph for an agent, with no hue', () => {
      const { fixture, host, query } = setup()
      host.avatar.set({ kind: 'agent' })
      fixture.detectChanges()
      const frame = query('.ds-member__avatar')!

      expect(frame.classList).toContain('ds-member__avatar--agent')
      expect(frame.querySelector('.material-symbols-outlined')!.textContent?.trim()).toBe('smart_toy')
      expect(frame.querySelector('ds-avatar')).toBeNull()
      expect(frame.style.getPropertyValue('--ds-member-hue')).toBe('')
    })
  })

  describe('texts', () => {
    it('shows the name with its tooltip, and the note after it', () => {
      const { fixture, host, query } = setup()
      host.note.set('(you)')
      fixture.detectChanges()

      expect(query('.ds-member__name')!.getAttribute('title')).toBe('Ada Lovelace')
      expect(query('.ds-member__name')!.textContent).toBe('Ada Lovelace(you)')
      expect(query('.ds-member__note')!.textContent?.trim()).toBe('(you)')
    })

    it('shows no note when there is none', () => {
      const { query } = setup()

      expect(query('.ds-member__note')).toBeNull()
      expect(query('.ds-member__name')!.textContent).toBe('Ada Lovelace')
    })

    it('shows the detail line with its tooltip only when it has one', () => {
      const { fixture, host, query } = setup()
      expect(query('.ds-member__detail')).toBeNull()

      host.detail.set('ada@example.com')
      fixture.detectChanges()
      expect(query('.ds-member__detail')!.textContent?.trim()).toBe('ada@example.com')
      expect(query('.ds-member__detail')!.hasAttribute('title')).toBe(false)

      host.detailTitle.set('Why')
      fixture.detectChanges()
      expect(query('.ds-member__detail')!.getAttribute('title')).toBe('Why')
    })
  })
})
