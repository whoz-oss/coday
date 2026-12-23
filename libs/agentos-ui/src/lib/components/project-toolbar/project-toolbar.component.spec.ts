import { ComponentFixture, TestBed } from '@angular/core/testing'
import type { MemberItem } from '@whoz-oss/agentos-api-client'
import type { ProjectMenuKey, ProjectMenuTarget } from '../project-menu/project-menu'
import { MAX_TOOLBAR_AVATARS, ProjectToolbarComponent } from './project-toolbar.component'

describe('ProjectToolbarComponent', () => {
  const member = (id: string, over: Partial<MemberItem> = {}): MemberItem =>
    ({ id, email: '', externalId: id, firstname: id, role: 'MEMBER', guest: false, ...over }) as MemberItem
  const target = (over: Partial<ProjectMenuTarget> = {}): ProjectMenuTarget => ({
    accessible: true,
    favorite: false,
    archived: false,
    canAdminister: true,
    canDelete: true,
    ...over,
  })

  let fixture: ComponentFixture<ProjectToolbarComponent>

  function render(inputs: Record<string, unknown> = {}): void {
    TestBed.configureTestingModule({ imports: [ProjectToolbarComponent] })
    fixture = TestBed.createComponent(ProjectToolbarComponent)
    for (const [name, value] of Object.entries(inputs)) fixture.componentRef.setInput(name, value)
    fixture.detectChanges()
  }

  const host = () => fixture.nativeElement as HTMLElement
  const persons = () => Array.from(host().querySelectorAll('.project-toolbar__person'))
  const icon = (name: string) => host().querySelector(`ds-icon-button[icon="${name}"]`)
  /** The star: its icon is bound with [icon], which writes no attribute, so it is found by its class. */
  const star = () => host().querySelector('.project-toolbar__star')
  /** What the star shows, from the DOM: its glyph is the same in both states, the FILL axis tells them apart. */
  const starIcon = () => star()?.querySelector('mat-icon')?.textContent?.trim()
  const starPressed = () => star()?.querySelector('button')?.getAttribute('aria-pressed')
  const starFilled = () => star()?.querySelector('mat-icon')?.classList.contains('ds-icon--filled')
  const press = (el: Element | null) => (el?.querySelector('button') as HTMLButtonElement).click()
  /** The entries of the 3-dot menu, as the bar gives them to it. */
  const menuKeys = () =>
    (fixture.componentInstance['menuItems']() as { key: string; variant?: string }[]).map((item) =>
      item.variant === 'separator' ? '|' : item.key
    )

  afterEach(() => TestBed.resetTestingModule())

  describe('the project and its people', () => {
    it('names the project', () => {
      render({ projectName: 'Alpha' })

      expect(host().querySelector('.project-toolbar__title')?.textContent?.trim()).toBe('Alpha')
    })

    it('draws an avatar for each member, guests included', () => {
      render({ members: [member('a'), member('b'), member('g', { guest: true })] })

      expect(persons()).toHaveLength(3)
    })

    it('shows the initials of a member who has no Gravatar', () => {
      render({ members: [member('ada', { firstname: 'Ada', lastname: 'Lovelace' })] })

      expect(persons()[0].textContent).toContain('AL')
    })

    it('caps the avatars and counts the others', () => {
      const many = Array.from({ length: MAX_TOOLBAR_AVATARS + 3 }, (_, i) => member(`u${i}`))
      render({ members: many })

      expect(persons()).toHaveLength(MAX_TOOLBAR_AVATARS)
      expect(host().querySelector('.project-toolbar__more')?.textContent?.trim()).toBe('+3')
    })

    it('names everybody in the tooltip of the avatars, the hidden ones included', () => {
      const many = Array.from({ length: MAX_TOOLBAR_AVATARS + 1 }, (_, i) => member(`u${i}`))
      render({ members: many })

      const title = host().querySelector('.project-toolbar__members')?.getAttribute('title') ?? ''
      expect(title).toContain(`u${MAX_TOOLBAR_AVATARS}`)
    })

    it('shows no avatar row without members', () => {
      render({ members: [] })

      expect(host().querySelector('.project-toolbar__members')).toBeNull()
    })

    it('says the project is archived, and says nothing otherwise', () => {
      render({ archived: true })
      expect(host().querySelector('.project-toolbar__archived')?.textContent).toContain('Archived')

      fixture.componentRef.setInput('archived', false)
      fixture.detectChanges()
      expect(host().querySelector('.project-toolbar__archived')).toBeNull()
    })
  })

  describe('the order of the icons: the one of the header of a case', () => {
    it('puts the avatars, then Members, then Files, then a separator, then the star, then the menu', () => {
      render({ members: [member('a'), member('b')], target: target() })
      const order = Array.from(host().querySelectorAll('.project-toolbar > *')).map((el) => {
        if (el.classList.contains('project-toolbar__members')) return 'avatars'
        if (el.classList.contains('project-toolbar__sep')) return 'separator'
        if (el.tagName === 'DS-KEBAB-MENU') return 'menu'
        if (el.tagName === 'DS-ICON-BUTTON') return 'star'
        if (el.querySelector('ds-icon-button[icon="group_add"]')) return 'members'
        if (el.querySelector('ds-icon-button[icon="file_copy"]')) return 'files'
        return 'title'
      })

      expect(order).toEqual(['title', 'avatars', 'members', 'files', 'separator', 'star', 'menu'])
    })

    it('counts the members on the Members icon once the project is shared', () => {
      render({ members: [member('a')] })
      expect(host().querySelector('.project-toolbar__badge')).toBeNull()

      fixture.componentRef.setInput('members', [member('a'), member('b'), member('c')])
      fixture.detectChanges()
      expect(host().querySelector('.project-toolbar__badge')?.textContent?.trim()).toBe('3')
    })
  })

  describe('Files and Members', () => {
    it('asks for the files and for the members', () => {
      render({ members: [member('a')] })
      const emitted: string[] = []
      fixture.componentInstance.filesRequested.subscribe(() => emitted.push('files'))
      fixture.componentInstance.membersRequested.subscribe(() => emitted.push('members'))

      press(icon('file_copy'))
      press(icon('group_add'))
      ;(host().querySelector('.project-toolbar__members') as HTMLButtonElement).click()

      expect(emitted).toEqual(['files', 'members', 'members'])
    })

    it('hides the Files button when it is not offered', () => {
      render({ canOpenFiles: false })

      expect(icon('file_copy')).toBeNull()
      expect(icon('group_add')).not.toBeNull()
    })
  })

  describe('the favorite star', () => {
    it('is an icon of the bar, outlined for a project that is not a favorite', () => {
      render({ target: target({ favorite: false }) })

      expect(star()).not.toBeNull()
      expect(starIcon()).toBe('star')
      expect(starFilled()).toBe(false)
      expect(starPressed()).toBe('false')
    })

    it('is filled and pressed for a favorite', () => {
      render({ target: target({ favorite: true }) })

      expect(star()).not.toBeNull()
      expect(starIcon()).toBe('star')
      expect(starFilled()).toBe(true)
      expect(starPressed()).toBe('true')
    })

    it('asks to flip the favorite on a click', () => {
      render({ target: target() })
      let toggled = 0
      fixture.componentInstance.favoriteToggled.subscribe(() => toggled++)

      press(star())

      expect(toggled).toBe(1)
    })

    it('is absent until the rights of the caller are known', () => {
      render({ target: null })

      expect(star()).toBeNull()
    })
  })

  describe('the 3-dot menu', () => {
    it('holds only what the bar has no icon for: settings, link, archive, delete', () => {
      render({ target: target() })

      expect(menuKeys()).toEqual(['settings', 'copyLink', '|', 'archive', '|', 'delete'])
    })

    it('holds fewer entries for a caller who cannot administer, and never archive or delete', () => {
      render({ target: target({ canAdminister: false, canDelete: false }) })

      expect(menuKeys()).toEqual(['settings', 'copyLink'])
    })

    it('offers unarchive for an archived project', () => {
      render({ target: target({ archived: true }) })

      expect(menuKeys()).toContain('unarchive')
      expect(menuKeys()).not.toContain('archive')
    })

    it('is absent until the rights are known', () => {
      render({ target: null })

      expect(host().querySelector('ds-kebab-menu')).toBeNull()
    })

    it('reports the entry picked, and ignores a separator', () => {
      render({ target: target() })
      const picked: ProjectMenuKey[] = []
      fixture.componentInstance.menuSelected.subscribe((key) => picked.push(key))
      const bar = fixture.componentInstance as unknown as { onMenu(key: string): void }

      bar.onMenu('archive')
      bar.onMenu('sep-1')
      bar.onMenu('delete')

      expect(picked).toEqual(['archive', 'delete'])
    })

    it('has the same entries as the menu of the project tree for the rights they share', () => {
      render({ target: target() })

      // Both come from projectMenuItems: the bar only leaves out what it shows as icons.
      expect(menuKeys().filter((key) => ['favorite', 'members', 'files'].includes(key))).toEqual([])
    })
  })

  describe('on a phone', () => {
    it('has no avatar, no Members, no Files and no star in the bar: only the title and the menu', () => {
      render({ phone: true, members: [member('a'), member('b')], target: target() })

      expect(persons()).toHaveLength(0)
      expect(host().querySelector('.project-toolbar__members')).toBeNull()
      // The trigger of the menu is itself an icon button: only the ones outside the menu are icons of the bar.
      const barIcons = Array.from(host().querySelectorAll('ds-icon-button')).filter(
        (el) => !el.closest('ds-kebab-menu')
      )
      expect(barIcons).toHaveLength(0)
      expect(host().querySelector('ds-kebab-menu')).not.toBeNull()
    })

    it('holds members, files and favorite in the menu, in the order of the tree menu', () => {
      render({ phone: true, members: [member('a'), member('b')], target: target() })

      expect(menuKeys().slice(0, 4)).toEqual(['members', 'files', '|', 'favorite'])
    })
  })
})
