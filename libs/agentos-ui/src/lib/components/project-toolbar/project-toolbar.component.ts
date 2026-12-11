import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { toObservable, toSignal } from '@angular/core/rxjs-interop'
import type { MemberItem } from '@whoz-oss/agentos-api-client'
import { AvatarComponent, IconButtonComponent } from '@whoz-oss/design-system'
import { from, switchMap } from 'rxjs'
import { gravatarUrl } from '../../services/gravatar.utils'
import { avatarUrlsOf, hueOf, initialsOf } from '../case-chat/case-presence'
import { memberLabel } from '../namespace-members/namespace-members.util'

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
 * ProjectToolbarComponent — the bar of the landing page of a project (#2121): the same look and place as the header of
 * a case. It names the project, shows the avatars of **all its members** (guests included: a case started here is
 * shared with them, so they are shown before it starts) and holds the two tools of a case, Files and Members.
 *
 * Not the presence of the case header, which shows who is looking at a case right now: these are the people who belong
 * to the project, shown at all times. Presentational: the host opens the panels.
 *
 * A project is not related to the Coday local project / worktree.
 */
@Component({
  selector: 'agentos-project-toolbar',
  imports: [AvatarComponent, IconButtonComponent],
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

  readonly filesRequested = output<void>()
  readonly membersRequested = output<void>()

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

  /** Kept as a signal so a host can read whether the bar shows anybody. */
  readonly hasMembers = computed(() => this.memberList().length > 0)
}
