import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { toObservable, toSignal } from '@angular/core/rxjs-interop'
import type { MemberItem } from '@whoz-oss/agentos-api-client'
import { AvatarComponent, IconButtonComponent, KebabMenuComponent, type KebabMenuItem } from '@whoz-oss/design-system'
import { from, switchMap } from 'rxjs'
import { gravatarUrl } from '../../services/gravatar.utils'
import { avatarUrlsOf, hueOf, initialsOf } from '../case-chat/case-presence'
import { memberLabel } from '../namespace-members/namespace-members.util'
import {
  isProjectMenuKey,
  projectMenuItems,
  type ProjectMenuKey,
  type ProjectMenuTarget,
} from '../project-menu/project-menu'

/** Most avatars drawn in the bar: the others are counted ("+N") and named in the tooltip and the Members panel. */
export const MAX_TOOLBAR_AVATARS = 5

/** Rendered size of an avatar of the bar, in CSS pixels (Gravatar is requested at twice that). */
const AVATAR_SIZE = 32

/** One member of the project, as the bar draws it. */
export interface ToolbarMember {
  id: string
  label: string
  initials: string
  hue: number
  avatarUrl: string | null
}

/**
 * ProjectToolbarComponent — the bar of the landing page of a project (#2121): the same look, place and order of icons as
 * the header of a case. From left to right: the project, the avatars of **all its members** (guests included: a case
 * started here is shared with them, so they are shown before it starts), Members, Files, a separator, the favorite star,
 * and the 3-dot menu.
 *
 * The menu holds only what the bar does not show: settings, copy link, archive, delete, each according to the rights of the
 * caller. On a phone the bar shows no icon but the title, so the menu holds Members, Files and the favorite as well, in the
 * order of the tree menu. Its entries come from [projectMenuItems], the function the project tree uses too.
 *
 * Not the presence of the case header, which shows who is looking at a case right now: these are the people who belong
 * to the project, shown at all times. Presentational: the host opens the panels and does what the menu asks.
 *
 * A project is not related to the Coday local project / worktree.
 */
@Component({
  selector: 'agentos-project-toolbar',
  imports: [AvatarComponent, IconButtonComponent, KebabMenuComponent],
  templateUrl: './project-toolbar.component.html',
  styleUrl: './project-toolbar.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProjectToolbarComponent {
  /** Name of the project; null while it is not known. */
  readonly projectName = input<string | null>(null)

  /** Every member of the project. */
  readonly members = input<readonly MemberItem[]>([])

  /** Whether the Files button is offered. */
  readonly canOpenFiles = input(true)

  /**
   * The rights of the caller on the project, as the server computed them. Null while the project loads: the bar then shows
   * no star and no menu rather than guessing.
   */
  readonly target = input<ProjectMenuTarget | null>(null)

  /** A phone: no icons in the bar but the title, and a menu that holds them. */
  readonly phone = input(false)

  /** The project is archived: the bar says so. */
  readonly archived = input(false)

  readonly filesRequested = output<void>()
  readonly membersRequested = output<void>()
  readonly favoriteToggled = output<void>()
  readonly menuSelected = output<ProjectMenuKey>()

  private readonly memberList = computed<ToolbarMember[]>(() =>
    this.members().map((member) => {
      const label = memberLabel(member) || member.id
      return { id: member.id, label, initials: initialsOf(label) || '?', hue: hueOf(member.id), avatarUrl: null }
    })
  )

  /** Gravatar of each member by lowercase user id; the initials show for one that has none. */
  private readonly avatars = toSignal(
    toObservable(this.members).pipe(
      switchMap((members) =>
        from(
          avatarUrlsOf(
            members.map((member) => ({ id: member.id, email: member.email ?? '' })),
            (email) => gravatarUrl(email, AVATAR_SIZE)
          ).then((urls) => new Map(Array.from(urls, ([id, url]) => [id.toLowerCase(), url] as const)))
        )
      )
    ),
    { initialValue: new Map<string, string>() }
  )

  /** The avatars drawn, at most [MAX_TOOLBAR_AVATARS]. */
  protected readonly shown = computed<ToolbarMember[]>(() =>
    this.memberList()
      .slice(0, MAX_TOOLBAR_AVATARS)
      .map((member) => ({ ...member, avatarUrl: this.avatars().get(member.id.toLowerCase()) ?? null }))
  )

  /** How many members the avatars do not show. */
  protected readonly hiddenCount = computed(() => Math.max(0, this.memberList().length - MAX_TOOLBAR_AVATARS))

  /** Tooltip of the avatars: everybody, by name. */
  protected readonly membersTitle = computed(() => {
    const names = this.memberList().map((member) => member.label)
    return names.length === 0 ? 'Members' : `Members: ${names.join(', ')}`
  })

  protected readonly filesTitle = 'Project and namespace files'
  protected readonly membersButtonTitle = 'Members of the project'

  /** The number of members, on the badge of the Members icon once the project is shared. */
  protected readonly memberCount = computed(() => this.memberList().length)

  /** Whether the bar has the star: the caller reads the project, and it is not a phone (where the menu holds it). */
  protected readonly showStar = computed(() => this.target() !== null && !this.phone())

  protected readonly favorite = computed(() => this.target()?.favorite === true)

  /** Entries of the 3-dot menu: exactly what the bar does not show. Empty (no menu) until the rights are known. */
  protected readonly menuItems = computed<KebabMenuItem[]>(() => {
    const target = this.target()
    return target
      ? projectMenuItems(target, { inToolbar: true, phone: this.phone(), memberCount: this.memberCount() })
      : []
  })

  /** Kept as a signal so a host can read whether the bar shows anybody. */
  readonly hasMembers = computed(() => this.memberList().length > 0)

  protected onMenu(key: string): void {
    if (isProjectMenuKey(key)) this.menuSelected.emit(key)
  }
}
