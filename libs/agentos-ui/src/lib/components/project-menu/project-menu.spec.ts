import type { MyProjectItem, Project, ProjectListItem } from '@whoz-oss/agentos-api-client'
import {
  buildProjectGroups,
  isProjectMenuKey,
  menuTargetOf,
  menuTargetOfMine,
  menuTargetOfProject,
  projectMenuItems,
  type ProjectMenuTarget,
} from './project-menu'

describe('project menu entries', () => {
  const target = (over: Partial<ProjectMenuTarget> = {}): ProjectMenuTarget => ({
    accessible: true,
    favorite: false,
    archived: false,
    canAdminister: false,
    canDelete: false,
    ...over,
  })
  const tree = { inToolbar: false, phone: false }
  const bar = { inToolbar: true, phone: false }
  const phoneBar = { inToolbar: true, phone: true }

  /** The keys of the entries, separators shown as '|'. */
  const keys = (items: { key: string; variant?: string }[]) =>
    items.map((item) => (item.variant === 'separator' ? '|' : item.key))

  describe('rights of the tree menu', () => {
    it('gives a plain member members, files, favorite, details and the link, and nothing that changes the project', () => {
      expect(keys(projectMenuItems(target(), tree))).toEqual([
        'members',
        'files',
        '|',
        'favorite',
        'settings',
        'copyLink',
      ])
    })

    it('lists Members and Files first, then a separator, for every caller who can open the project', () => {
      for (const canAdminister of [true, false]) {
        const found = keys(projectMenuItems(target({ canAdminister, canDelete: canAdminister }), tree))

        expect(found.slice(0, 3)).toEqual(['members', 'files', '|'])
      }
    })

    it('labels Members plainly in the tree, where the member count is not known', () => {
      const members = projectMenuItems(target(), tree).find((item) => item.key === 'members')

      expect(members).toMatchObject({ label: 'Members', icon: 'group' })
    })

    it('adds archive for who administers the project', () => {
      expect(keys(projectMenuItems(target({ canAdminister: true }), tree))).toEqual([
        'members',
        'files',
        '|',
        'favorite',
        'settings',
        'copyLink',
        '|',
        'archive',
      ])
    })

    it('adds delete last, after a separator, for who can delete', () => {
      expect(keys(projectMenuItems(target({ canAdminister: true, canDelete: true }), tree))).toEqual([
        'members',
        'files',
        '|',
        'favorite',
        'settings',
        'copyLink',
        '|',
        'archive',
        '|',
        'delete',
      ])
    })

    it('offers unarchive instead of archive for an archived project', () => {
      const items = projectMenuItems(target({ canAdminister: true, archived: true }), tree)

      expect(keys(items)).toContain('unarchive')
      expect(keys(items)).not.toContain('archive')
    })

    it('never offers archive or unarchive to somebody who cannot administer', () => {
      for (const archived of [true, false]) {
        const found = keys(projectMenuItems(target({ archived }), tree))
        expect(found).not.toContain('archive')
        expect(found).not.toContain('unarchive')
      }
    })

    it('never offers delete to somebody who cannot delete, whatever else they can do', () => {
      expect(keys(projectMenuItems(target({ canAdminister: true, canDelete: false }), tree))).not.toContain('delete')
    })

    it('a locked project has no menu at all', () => {
      expect(projectMenuItems(target({ accessible: false, canAdminister: true, canDelete: true }), tree)).toEqual([])
      expect(projectMenuItems(target({ accessible: false }), phoneBar)).toEqual([])
    })

    it('labels the favorite entry after the current state', () => {
      const add = projectMenuItems(target(), tree).find((item) => item.key === 'favorite')
      const remove = projectMenuItems(target({ favorite: true }), tree).find((item) => item.key === 'favorite')

      expect(add).toMatchObject({ label: 'Add to favorites', icon: 'star', iconFilled: false })
      expect(remove).toMatchObject({ label: 'Remove from favorites', icon: 'star', iconFilled: true })
    })

    it('calls the settings entry Details for a caller who cannot change them, Settings for one who can', () => {
      const label = (canAdminister: boolean) =>
        projectMenuItems(target({ canAdminister }), tree).find((item) => item.key === 'settings')?.label

      expect(label(false)).toBe('Details')
      expect(label(true)).toBe('Settings')
    })

    it('counts the members in the label once there are several, on the menu of a phone toolbar', () => {
      const label = (memberCount: number) =>
        projectMenuItems(target(), { ...phoneBar, memberCount }).find((item) => item.key === 'members')?.label

      expect(label(0)).toBe('Members')
      expect(label(1)).toBe('Members')
      expect(label(4)).toBe('Members (4)')
    })

    it('marks delete as dangerous', () => {
      const del = projectMenuItems(target({ canAdminister: true, canDelete: true }), tree).find(
        (i) => i.key === 'delete'
      )

      expect(del).toMatchObject({ variant: 'danger', label: 'Delete project…' })
    })
  })

  describe('the toolbar menu holds only what the bar does not show', () => {
    it('leaves out favorite, members and files, which are icons of the bar', () => {
      expect(keys(projectMenuItems(target({ canAdminister: true, canDelete: true }), bar))).toEqual([
        'settings',
        'copyLink',
        '|',
        'archive',
        '|',
        'delete',
      ])
    })

    it('is a short menu for a plain member', () => {
      expect(keys(projectMenuItems(target(), bar))).toEqual(['settings', 'copyLink'])
    })

    it('on a phone, where the bar has none of those icons, holds members, files and favorite again, in the order of the tree', () => {
      expect(keys(projectMenuItems(target({ canAdminister: true, canDelete: true }), phoneBar))).toEqual([
        'members',
        'files',
        '|',
        'favorite',
        'settings',
        'copyLink',
        '|',
        'archive',
        '|',
        'delete',
      ])
    })

    it('holds, on a larger screen, exactly what the bar has no icon for', () => {
      const onBar = keys(projectMenuItems(target({ canAdminister: true, canDelete: true }), bar))
      const onPhone = keys(projectMenuItems(target({ canAdminister: true, canDelete: true }), phoneBar))

      // What the phone menu adds is the three icons of the bar: nothing else differs.
      expect(onPhone.filter((key) => !onBar.includes(key))).toEqual(['members', 'files', 'favorite'])
    })

    it('gives the phone toolbar exactly the entries and order of the tree menu', () => {
      for (const canAdminister of [true, false]) {
        for (const canDelete of [true, false]) {
          for (const archived of [true, false]) {
            for (const favorite of [true, false]) {
              const t = target({ canAdminister, canDelete, archived, favorite })

              expect(keys(projectMenuItems(t, phoneBar))).toEqual(keys(projectMenuItems(t, tree)))
            }
          }
        }
      }
    })

    it('the desktop toolbar menu is the tree menu minus its icons, in the same order', () => {
      const entries = (items: { key: string; variant?: string }[]) =>
        items.filter((item) => item.variant !== 'separator').map((item) => item.key)

      for (const canAdminister of [true, false]) {
        for (const canDelete of [true, false]) {
          for (const archived of [true, false]) {
            for (const favorite of [true, false]) {
              const t = target({ canAdminister, canDelete, archived, favorite })

              expect(entries(projectMenuItems(t, bar))).toEqual(
                entries(projectMenuItems(t, tree)).filter((key) => !['members', 'files', 'favorite'].includes(key))
              )
            }
          }
        }
      }
    })

    it('has the same rights as the tree menu for every entry they share', () => {
      // Separators are numbered by their position, which differs with what is above them: only the entries are compared.
      const shared = (items: { key: string; variant?: string }[]) =>
        items
          .filter((item) => item.variant !== 'separator')
          .map((item) => item.key)
          .filter((k) => !['favorite', 'members', 'files'].includes(k))

      for (const canAdminister of [true, false]) {
        for (const canDelete of [true, false]) {
          for (const archived of [true, false]) {
            const t = target({ canAdminister, canDelete, archived })
            expect(shared(projectMenuItems(t, bar))).toEqual(shared(projectMenuItems(t, tree)))
          }
        }
      }
    })
  })

  describe('no separator is ever leading, trailing or doubled', () => {
    it('whatever the rights and the place', () => {
      for (const options of [tree, bar, phoneBar]) {
        for (const canAdminister of [true, false]) {
          for (const canDelete of [true, false]) {
            for (const archived of [true, false]) {
              const found = keys(projectMenuItems(target({ canAdminister, canDelete, archived }), options))
              expect(found[0]).not.toBe('|')
              expect(found[found.length - 1]).not.toBe('|')
              expect(found.join(',')).not.toContain('|,|')
            }
          }
        }
      }
    })
  })

  describe('the keys', () => {
    it('tells the entries from the separators', () => {
      expect(isProjectMenuKey('delete')).toBe(true)
      expect(isProjectMenuKey('favorite')).toBe(true)
      expect(isProjectMenuKey('sep-1')).toBe(false)
      expect(isProjectMenuKey('')).toBe(false)
    })

    it('every key a menu can emit is a known one', () => {
      const found = projectMenuItems(target({ canAdminister: true, canDelete: true }), tree).filter(
        (item) => item.variant !== 'separator'
      )

      expect(found.every((item) => isProjectMenuKey(item.key))).toBe(true)
    })
  })
})

describe('menu targets', () => {
  const item = (over: Partial<ProjectListItem> = {}): ProjectListItem => ({
    id: 'p-1',
    namespaceId: 'ns-1',
    name: 'Alpha',
    accessible: true,
    ...over,
  })

  it('reads an absent favorite or archived flag as false', () => {
    expect(menuTargetOf(item())).toMatchObject({ favorite: false, archived: false })
  })

  it('takes the rights of a list item from its role: ADMIN administers and deletes, MEMBER and none do not', () => {
    expect(menuTargetOf(item({ role: 'ADMIN' }))).toMatchObject({ canAdminister: true, canDelete: true })
    expect(menuTargetOf(item({ role: 'MEMBER' }))).toMatchObject({ canAdminister: false, canDelete: false })
    expect(menuTargetOf(item({ role: null, accessible: false }))).toMatchObject({
      accessible: false,
      canAdminister: false,
      canDelete: false,
    })
  })

  it('takes the rights of the project in view from what the server computed', () => {
    const project = {
      id: 'p-1',
      namespaceId: 'ns-1',
      name: 'Alpha',
      guest: false,
      canContribute: true,
      canAdminister: true,
      canDelete: false,
      favorite: true,
      archived: true,
    } satisfies Project

    expect(menuTargetOfProject(project)).toEqual({
      accessible: true,
      favorite: true,
      archived: true,
      canAdminister: true,
      canDelete: false,
    })
  })

  it('does not let a project without canDelete be deleted', () => {
    const project: Project = {
      id: 'p-1',
      namespaceId: 'ns-1',
      name: 'A',
      guest: false,
      canContribute: true,
      canAdminister: true,
    }

    expect(menuTargetOfProject(project).canDelete).toBe(false)
  })

  it('never lets a guest administer or delete, even with an ADMIN role', () => {
    const mine = (over: Partial<MyProjectItem>): MyProjectItem => ({
      id: 'p-1',
      namespaceId: 'ns-1',
      namespaceName: 'Acme',
      name: 'Alpha',
      role: 'MEMBER',
      guest: false,
      ...over,
    })

    expect(menuTargetOfMine(mine({ role: 'ADMIN' }))).toMatchObject({ canAdminister: true, canDelete: true })
    expect(menuTargetOfMine(mine({ role: 'ADMIN', guest: true }))).toMatchObject({
      canAdminister: false,
      canDelete: false,
    })
    expect(menuTargetOfMine(mine({ role: 'MEMBER', guest: true }))).toMatchObject({
      canAdminister: false,
      canDelete: false,
    })
  })
})

describe('buildProjectGroups', () => {
  const item = (name: string, over: Partial<ProjectListItem> = {}): ProjectListItem => ({
    id: name.toLowerCase(),
    namespaceId: 'ns-1',
    name,
    accessible: true,
    ...over,
  })
  const names = (projects: ProjectListItem[]) => projects.map((project) => project.name)

  it('pins the starred projects at the top, sorted by name, and keeps the others in the order given', () => {
    const groups = buildProjectGroups([
      item('Zulu', { favorite: true }),
      item('Mike'),
      item('alpha', { favorite: true }),
      item('Bravo'),
    ])

    expect(names(groups.favorites)).toEqual(['alpha', 'Zulu'])
    expect(names(groups.others)).toEqual(['Mike', 'Bravo'])
    expect(groups.archived).toEqual([])
  })

  it('sorts the favorites ignoring case and accents, with numbers in numeric order', () => {
    const groups = buildProjectGroups([
      item('Projet 10', { favorite: true }),
      item('Étoile', { favorite: true }),
      item('Projet 2', { favorite: true }),
    ])

    expect(names(groups.favorites)).toEqual(['Étoile', 'Projet 2', 'Projet 10'])
  })

  it('moves an archived project out of the tree, to the Archives, sorted by name', () => {
    const groups = buildProjectGroups([
      item('Old b', { archived: true }),
      item('Current'),
      item('Old a', { archived: true }),
    ])

    expect(names(groups.archived)).toEqual(['Old a', 'Old b'])
    expect(names(groups.others)).toEqual(['Current'])
    expect(groups.favorites).toEqual([])
  })

  it('puts a project that is both starred and archived under Archives only: archiving wins', () => {
    const groups = buildProjectGroups([item('Both', { favorite: true, archived: true })])

    expect(names(groups.archived)).toEqual(['Both'])
    expect(groups.favorites).toEqual([])
    expect(groups.others).toEqual([])
  })

  it('puts every project in exactly one group, and mutates nothing', () => {
    const input = [
      item('A', { favorite: true }),
      item('B', { archived: true }),
      item('C'),
      item('D', { favorite: true, archived: true }),
    ]
    const copy = [...input]

    const groups = buildProjectGroups(input)

    expect([...groups.favorites, ...groups.others, ...groups.archived].map((p) => p.id).sort()).toEqual([
      'a',
      'b',
      'c',
      'd',
    ])
    expect(input).toEqual(copy)
  })

  it('gives empty groups for no project', () => {
    expect(buildProjectGroups([])).toEqual({ favorites: [], others: [], archived: [] })
  })
})
