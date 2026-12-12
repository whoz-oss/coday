import { LowerCasePipe } from '@angular/common'
import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { toObservable, toSignal } from '@angular/core/rxjs-interop'
import type { MemberItem } from '@whoz-oss/agentos-api-client'
import { AvatarComponent, ButtonDirective, PanelSectionComponent, SidePanelComponent } from '@whoz-oss/design-system'
import { from, switchMap } from 'rxjs'
import { gravatarUrl } from '../../services/gravatar.utils'
import { avatarUrlsOf, hueOf, initialsOf } from '../case-chat/case-presence'
import { memberLabel } from '../namespace-members/namespace-members.util'

/** Size of the avatars of the rows, in CSS pixels (Gravatar is requested at twice that). */
const AVATAR_SIZE = 22

/** One row of the panel. */
export interface ProjectMemberRow {
  id: string
  label: string
  email: string | null
  role: string
  guest: boolean
  initials: string
  hue: number
}

/**
 * ProjectMembersPanelComponent — the read-only list of the members of a project (#2121), in the right drawer of its
 * landing page: who belongs to the project, with their role, guests apart. Nothing is edited here: a caller who can
 * administer the project gets a "Manage members" button to the project settings page, where the roster is edited.
 *
 * Presentational: the host owns the data and the navigation.
 */
@Component({
  selector: 'agentos-project-members-panel',
  imports: [AvatarComponent, ButtonDirective, LowerCasePipe, PanelSectionComponent, SidePanelComponent],
  templateUrl: './project-members-panel.component.html',
  styleUrl: './project-members-panel.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProjectMembersPanelComponent {
  /** Every member of the project, guests included. */
  readonly members = input<readonly MemberItem[]>([])

  /** Whether the caller administers the project: the panel then offers the way to the page that edits the roster. */
  readonly canManage = input(false)

  readonly manageRequested = output<void>()
  readonly closeRequested = output<void>()

  private readonly rows = computed<ProjectMemberRow[]>(() =>
    this.members().map((member) => {
      const label = memberLabel(member) || member.id
      return {
        id: member.id,
        label,
        email: member.email && member.email !== label ? member.email : null,
        role: member.role,
        guest: member.guest === true,
        initials: initialsOf(label) || '?',
        hue: hueOf(member.id),
      }
    })
  )

  /** The people of the namespace on the project. */
  protected readonly people = computed(() => this.rows().filter((row) => !row.guest))

  /** The people outside the namespace on the project. */
  protected readonly guests = computed(() => this.rows().filter((row) => row.guest))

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

  protected avatarOf(id: string): string | null {
    return this.avatars().get(id.toLowerCase()) ?? null
  }
}
