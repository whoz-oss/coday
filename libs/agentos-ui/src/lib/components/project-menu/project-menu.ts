import type { MyProjectItem, Project, ProjectListItem } from '@whoz-oss/agentos-api-client'
import type { KebabMenuItem } from '@whoz-oss/design-system'
import { compareNamespaceNames } from '../case-shell/namespace-visibility'

/**
 * What a project menu needs to know about a project and the caller: the rights the server computed, never inferred here.
 * Built by [menuTargetOf] from a list item, a `mine` item or the project itself, so the tree and the toolbar of the
 * landing page build their entries from the same facts.
 */
export interface ProjectMenuTarget {
  /** The caller reads the content of the project. A locked project has no menu. */
  accessible: boolean
  favorite: boolean
  archived: boolean
  /** The caller edits the project and archives it (project admin, namespace admin, super-admin). */
  canAdminister: boolean
  /** The caller deletes the project. */
  canDelete: boolean
}

/** Where the menu is drawn, which decides what it holds. */
export interface ProjectMenuOptions {
  /**
   * The menu belongs to the toolbar of the project (true) or to a row of the tree (false). The toolbar has icons of its own
   * for favorite, members and files; a row of the tree has none, so its menu holds all three and opens the panel on the
   * project page.
   */
  inToolbar: boolean
  /**
   * A phone: the toolbar shows none of its icons, so its menu holds the same entries, in the same order, as a tree row
   * (#2163).
   */
  phone: boolean
  /** The number of members, shown in the label of the Members entry. */
  memberCount?: number
}

/** Keys of the entries, emitted on selection. */
export type ProjectMenuKey =
  | 'favorite'
  | 'members'
  | 'files'
  | 'settings'
  | 'copyLink'
  | 'archive'
  | 'unarchive'
  | 'delete'

/** The keys a menu emits are exactly these: anything else is a separator. */
export const PROJECT_MENU_KEYS: readonly ProjectMenuKey[] = [
  'favorite',
  'members',
  'files',
  'settings',
  'copyLink',
  'archive',
  'unarchive',
  'delete',
]

/** The entries the toolbar of a larger screen shows as icons of its bar, so its menu leaves them out. */
const BAR_ICON_KEYS: readonly ProjectMenuKey[] = ['members', 'files', 'favorite']

export function isProjectMenuKey(key: string): key is ProjectMenuKey {
  return (PROJECT_MENU_KEYS as readonly string[]).includes(key)
}

/** The menu facts of a project of the tree. Absent flags read as false. */
export function menuTargetOf(project: ProjectListItem): ProjectMenuTarget {
  return {
    accessible: project.accessible,
    favorite: project.favorite === true,
    archived: project.archived === true,
    // The role of the list is ADMIN for a project admin, a namespace admin and a super-admin alike.
    canAdminister: project.role === 'ADMIN',
    canDelete: project.role === 'ADMIN',
  }
}

/** The menu facts of the project in view, from its own record: the server says what the caller can do. */
export function menuTargetOfProject(project: Project): ProjectMenuTarget {
  return {
    accessible: true,
    favorite: project.favorite === true,
    archived: project.archived === true,
    canAdminister: project.canAdminister,
    canDelete: project.canDelete === true,
  }
}

/** The menu facts of a project of the caller's own list (the entry point of a guest): they read it, they administer what they are admin of. */
export function menuTargetOfMine(project: MyProjectItem): ProjectMenuTarget {
  return {
    accessible: true,
    favorite: project.favorite === true,
    archived: project.archived === true,
    canAdminister: project.role === 'ADMIN' && !project.guest,
    canDelete: project.role === 'ADMIN' && !project.guest,
  }
}

/**
 * The entries of the menu of a project, in sections joined by separators (never a leading, trailing or doubled one).
 * An entry the caller cannot use is absent, never disabled. The one place the rights of the menu are written:
 *
 * - **members** and **files**: first (#2160). In the menu of a tree row and in the toolbar menu on a phone, where the bar
 *   shows no icons. Never in the toolbar menu on a larger screen, where they are icons of the bar;
 * - **favorite**: anyone who reads the project, a guest included. In the menu of a tree row, and of the toolbar on a phone;
 *   not in the toolbar menu on a larger screen, where the star is an icon of the bar;
 * - **settings** (called Details for a caller who cannot change them) and **copy link**: anyone who reads the project;
 * - **archive** or **unarchive**: who administers the project;
 * - **delete**: who can delete it, last, in red, after a separator.
 *
 * A project the caller cannot read has no menu at all.
 *
 * One order for every project menu: Members, Files | Favorite, Settings, Copy link | Archive | Delete. The toolbar of a
 * larger screen leaves out Members, Files and Favorite, which are icons of its bar, so its menu holds exactly what the
 * bar does not show (#2163).
 */
export function projectMenuItems(target: ProjectMenuTarget, options: ProjectMenuOptions): KebabMenuItem[] {
  if (!target.accessible) return []
  const onDesktopBar = options.inToolbar && !options.phone

  // One definition of the two entries, so that the tree and the phone bar cannot drift. `memberCount` is unknown in the
  // tree: the label is then plain.
  const membersAndFiles = (): KebabMenuItem[] => {
    const members = options.memberCount ?? 0
    return [
      { key: 'members', label: members > 1 ? `Members (${members})` : 'Members', icon: 'group' },
      { key: 'files', label: 'Files', icon: 'file_copy' },
    ]
  }
  const favoriteEntry = (): KebabMenuItem =>
    target.favorite
      ? { key: 'favorite', label: 'Remove from favorites', icon: 'star', iconFilled: true }
      : { key: 'favorite', label: 'Add to favorites', icon: 'star', iconFilled: false }

  const settingsAndLink = (): KebabMenuItem[] => [
    { key: 'settings', label: target.canAdminister ? 'Settings' : 'Details', icon: 'settings' },
    { key: 'copyLink', label: 'Copy project link', icon: 'link' },
  ]

  // The one order of every place: what opens the panels first, then the project's own entries.
  const sections: KebabMenuItem[][] = [membersAndFiles(), [favoriteEntry(), ...settingsAndLink()]]

  if (target.canAdminister) {
    sections.push([
      target.archived
        ? { key: 'unarchive', label: 'Unarchive', icon: 'unarchive' }
        : { key: 'archive', label: 'Archive', icon: 'archive' },
    ])
  }

  if (target.canDelete) {
    sections.push([{ key: 'delete', label: 'Delete project…', icon: 'delete', variant: 'danger' }])
  }

  // The bar of a larger screen shows some entries as icons: leave them out, then the sections left empty, so that the
  // separators below are counted on what remains.
  const shown = onDesktopBar
    ? sections
        .map((section) => section.filter((item) => !(BAR_ICON_KEYS as readonly string[]).includes(item.key)))
        .filter((section) => section.length > 0)
    : sections

  return shown.flatMap((section, index) =>
    index === 0
      ? section
      : [{ key: `sep-${index}`, label: '', variant: 'separator' } satisfies KebabMenuItem, ...section]
  )
}

/** The three groups of the project tree. */
export interface ProjectGroups {
  /** Starred projects that are not archived, by name. They are pinned at the top. */
  favorites: ProjectListItem[]
  /** The other active projects, in the order they were given. */
  others: ProjectListItem[]
  /** The archived projects, by name: they leave the tree for the Archives folder. */
  archived: ProjectListItem[]
}

/**
 * Splits the projects of the tree into the starred ones (pinned at the top, sorted by name), the others (kept in the order
 * given: the caller sorts them, by activity) and the archived ones (by name, under Archives). Archiving wins over a star:
 * an archived project is only ever under Archives. Every project is in exactly one group, and none is mutated.
 */
export function buildProjectGroups(projects: readonly ProjectListItem[]): ProjectGroups {
  const archived = projects.filter((project) => project.archived === true).sort(compareNamespaceNames)
  const active = projects.filter((project) => project.archived !== true)
  return {
    favorites: active.filter((project) => project.favorite === true).sort(compareNamespaceNames),
    others: active.filter((project) => project.favorite !== true),
    archived,
  }
}
