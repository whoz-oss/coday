import { HttpErrorResponse } from '@angular/common/http'
import { LowerCasePipe } from '@angular/common'
import {
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  inject,
  input,
  output,
  signal,
  untracked,
} from '@angular/core'
import { takeUntilDestroyed, toObservable, toSignal } from '@angular/core/rxjs-interop'
import { ProjectApiService, type MemberItem, type UserMembershipRole } from '@whoz-oss/agentos-api-client'
import {
  AutocompleteInputComponent,
  AutocompleteItem,
  ButtonDirective,
  ConfirmDialogComponent,
  CopyButtonComponent,
  EmptyStateComponent,
  MemberAvatar,
  MemberRoleOption,
  MemberRowComponent,
  NoticeComponent,
  PanelSectionComponent,
  SidePanelComponent,
} from '@whoz-oss/design-system'
import { from, switchMap } from 'rxjs'
import { gravatarUrl } from '../../services/gravatar.utils'
import { NamespaceMemberStateService } from '../../services/namespace-member-state.service'
import { UserStateService } from '../../services/user-state.service'
import { GuestCandidateAutocompleteDataSource } from '../case-members/guest-candidate.data-source'
import { avatarUrlsOf, hueOf, initialsOf } from '../case-chat/case-presence'
import {
  MemberCandidate,
  NamespaceMemberAutocompleteDataSource,
} from '../namespace-members/namespace-member.data-source'
import { hasProjectAdmin, ProjectRosterEntry, rosterDelta, rosterErrorMessage, toRoster } from './project-members.util'

/** Size of the avatars of the rows, in CSS pixels (Gravatar is requested at twice that). */
const AVATAR_SIZE = 22

/** What the guests are told they get: the panel says it before the invitation, and the server refuses without it. */
export const GUEST_RISK_TEXT =
  'Guests can read every case and every file of this project, including anything the agents took from the ' +
  'namespace files and wrote there.'

/**
 * ProjectMembersPanelComponent — the Participants panel of a project (#2121, #2158), in the right drawer of its landing
 * page. Same design and same flow as the one of a case (`agentos-case-members`), without the agents: a project has no
 * agent room.
 *
 * The roster is shown in two lists. The Members (people of the namespace) have one role each, ADMIN or MEMBER; the Guests
 * (outside the namespace) are MEMBER only and removable. A caller who can administer the project ([canManage]) edits: the
 * role of a row, the removal of a row, "Add a member…" among the members of the namespace, and "Invite someone outside the
 * namespace…", which goes through a confirmation of what the guest will read. Save sends only what changed, Cancel closes.
 * Anybody else reads the same two lists, with no control.
 *
 * The host owns the roster it already holds ([members]) and the refresh of its state ([saved]); the panel owns the edit.
 * A roster handed over while the user has unsaved edits is not applied over them.
 */
@Component({
  selector: 'agentos-project-members-panel',
  imports: [
    AutocompleteInputComponent,
    ButtonDirective,
    ConfirmDialogComponent,
    CopyButtonComponent,
    EmptyStateComponent,
    LowerCasePipe,
    MemberRowComponent,
    NoticeComponent,
    PanelSectionComponent,
    SidePanelComponent,
  ],
  templateUrl: './project-members-panel.component.html',
  styleUrl: './project-members-panel.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProjectMembersPanelComponent {
  private readonly destroyRef = inject(DestroyRef)
  private readonly api = inject(ProjectApiService)
  private readonly namespaceMembers = inject(NamespaceMemberStateService)
  private readonly userState = inject(UserStateService)

  readonly projectId = input.required<string>()
  /** Namespace of the project: the source of the member candidates. */
  readonly namespaceId = input.required<string>()
  /** The roster the host already holds, guests included. */
  readonly members = input<readonly MemberItem[]>([])
  /** Whether the caller administers the project: the panel then edits the roster. */
  readonly canManage = input(false)

  readonly closeRequested = output<void>()
  /** The roster was changed on the server (saved, or a guest invited): the host refreshes what it holds. */
  readonly saved = output<void>()

  /** The current user: their row is a badge (no role change, no remove). */
  protected readonly currentUser = this.userState.currentUser

  protected readonly roster = signal<ProjectRosterEntry[]>([])
  private originalRoster: ProjectRosterEntry[] = []
  protected readonly isSubmitting = signal(false)
  protected readonly errorMessage = signal<string | null>(null)

  /** The people of the namespace on the project. */
  protected readonly people = computed(() => this.roster().filter((entry) => !entry.guest))
  /** The people outside the namespace on the project. */
  protected readonly guests = computed(() => this.roster().filter((entry) => entry.guest))
  protected readonly hasGuests = computed(() => this.guests().length > 0)

  protected readonly dirty = computed(() => rosterDelta(this.originalRoster, this.roster()).length > 0)
  /** True when the edited roster would leave the project with no ADMIN of its own: blocks Save. */
  protected readonly wouldLockOutAdmins = computed(() => this.roster().length > 0 && !hasProjectAdmin(this.roster()))

  private readonly avatars = toSignal(
    toObservable(this.roster).pipe(
      switchMap((roster) =>
        from(
          avatarUrlsOf(
            roster.map((entry) => ({ id: entry.userId, email: entry.email ?? '' })),
            (email) => gravatarUrl(email, AVATAR_SIZE)
          ).then((urls) => new Map(Array.from(urls, ([id, url]) => [id.toLowerCase(), url] as const)))
        )
      )
    ),
    { initialValue: new Map<string, string>() }
  )

  protected avatarOf(userId: string): string | null {
    return this.avatars().get(userId.toLowerCase()) ?? null
  }

  protected initials(label: string): string {
    return initialsOf(label) || '?'
  }

  protected hue(userId: string): number {
    return hueOf(userId)
  }

  /** The roles a namespace member can be given. */
  protected readonly roleOptions: MemberRoleOption[] = [
    { value: 'MEMBER', label: 'Member' },
    { value: 'ADMIN', label: 'Admin' },
  ]

  /** The avatar of a person: their photo or initials, framed in the colour of their avatar in the conversation. */
  protected personAvatar(userId: string, label: string): MemberAvatar {
    return this.personAvatars().get(userId) ?? this.buildPersonAvatar(userId, label)
  }

  // One stable object per person, so that a row is not given a new avatar on every check.
  private readonly personAvatars = computed(
    () =>
      new Map(
        this.roster().map(
          (entry) => [entry.userId, this.buildPersonAvatar(entry.userId, entry.label)] as [string, MemberAvatar]
        )
      )
  )

  private buildPersonAvatar(userId: string, label: string): MemberAvatar {
    return { kind: 'person', src: this.avatarOf(userId), initials: this.initials(label), hue: this.hue(userId) }
  }

  // ── Candidates ──
  /** The members of the namespace: the only users a project member can be picked from. */
  private readonly candidateUsers = signal<MemberCandidate[]>([])
  private candidatesLoadedFor: string | null = null

  protected readonly memberDataSource = new NamespaceMemberAutocompleteDataSource(
    () => this.candidateUsers(),
    () => new Set(this.roster().map((entry) => entry.userId))
  )

  // ── Guests ──
  protected readonly guestDataSource = new GuestCandidateAutocompleteDataSource(
    (query) => this.api.searchGuestCandidates(this.projectId(), query),
    () => new Set(this.roster().flatMap((entry) => (entry.externalId ? [entry.externalId] : [])))
  )
  /** The suggestion picked, whose invitation waits for the confirmation of the warning. */
  protected readonly pendingGuest = signal<AutocompleteItem | null>(null)
  protected readonly confirmingGuest = signal(false)
  protected readonly isInvitingGuest = signal(false)
  /** Name of the guest just added, for the hint that offers the link of the project. */
  protected readonly invitedGuest = signal<string | null>(null)
  protected readonly guestRiskText = GUEST_RISK_TEXT

  /** Link to the project, to give to a guest: they cannot find it in a list, the namespace not being theirs. */
  protected readonly projectLink = computed(
    () => `${window.location.origin}/agentos/home?ns=${this.namespaceId()}&project=${this.projectId()}`
  )

  constructor() {
    // The roster the host holds, until the user has edits of their own.
    effect(() => {
      const members = this.members()
      untracked(() => {
        if (!this.dirty()) this.applyMembers(members)
      })
    })
    // The candidates of the namespace, for whoever can add somebody, once per namespace.
    effect(() => {
      const namespaceId = this.namespaceId()
      if (!this.canManage()) return
      untracked(() => this.loadCandidates(namespaceId))
    })
  }

  private applyMembers(members: readonly MemberItem[]): void {
    const roster = toRoster(members)
    this.originalRoster = roster
    this.roster.set(roster)
  }

  private loadCandidates(namespaceId: string): void {
    if (this.candidatesLoadedFor === namespaceId) return
    this.candidatesLoadedFor = namespaceId
    // A caller who cannot list the members of the namespace simply gets no suggestion.
    this.namespaceMembers
      .listMembers(namespaceId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (members) => this.candidateUsers.set(members),
        error: () => this.candidateUsers.set([]),
      })
  }

  // ── Edit ──
  protected onMemberSelected(item: AutocompleteItem): void {
    if (this.roster().some((entry) => entry.userId === item.id)) return
    this.roster.update((entries) => [
      ...entries,
      { userId: item.id, label: item.name, email: item.description, role: 'MEMBER', guest: false },
    ])
  }

  protected removeMember(userId: string): void {
    this.roster.update((entries) => entries.filter((entry) => entry.userId !== userId))
  }

  protected setMemberRole(userId: string, role: string): void {
    this.roster.update((entries) =>
      entries.map((entry) => {
        if (entry.userId !== userId) return entry
        // A guest is a MEMBER of the project and never an ADMIN: the server refuses it (422).
        return { ...entry, role: role === 'ADMIN' && !entry.guest ? 'ADMIN' : 'MEMBER' }
      })
    )
  }

  protected submit(): void {
    if (this.isSubmitting() || !this.canManage()) return
    if (this.wouldLockOutAdmins()) {
      this.errorMessage.set('At least one ADMIN must remain on the project. Assign ADMIN to someone before saving.')
      return
    }
    const delta = rosterDelta(this.originalRoster, this.roster())
    if (delta.length === 0) {
      this.closeRequested.emit()
      return
    }
    this.isSubmitting.set(true)
    this.errorMessage.set(null)
    const body = delta.map((entry) => ({
      userId: entry.userId,
      ...(entry.role ? { role: entry.role } : {}),
    })) as unknown as UserMembershipRole[]
    this.api
      .updateMembers(this.projectId(), body)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (members) => {
          this.isSubmitting.set(false)
          this.applyMembers(members)
          this.saved.emit()
          this.closeRequested.emit()
        },
        error: (err: HttpErrorResponse) => {
          this.isSubmitting.set(false)
          this.errorMessage.set(rosterErrorMessage(err.status, err.error?.message))
        },
      })
  }

  protected cancel(): void {
    this.closeRequested.emit()
  }

  // ── Guest invitation ──
  protected onGuestPicked(item: AutocompleteItem): void {
    if (this.isInvitingGuest()) return
    this.pendingGuest.set(item)
    this.confirmingGuest.set(true)
  }

  protected cancelGuest(): void {
    this.confirmingGuest.set(false)
    this.pendingGuest.set(null)
  }

  protected confirmGuest(): void {
    const picked = this.pendingGuest()
    this.confirmingGuest.set(false)
    this.pendingGuest.set(null)
    if (!picked || this.isInvitingGuest() || !this.canManage()) return
    this.isInvitingGuest.set(true)
    this.errorMessage.set(null)
    this.invitedGuest.set(null)
    // The item id of the guest autocomplete is the external id, which is what the invitation takes.
    this.api
      .inviteGuest(this.projectId(), { externalId: picked.id, acknowledgedRisk: true })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (members) => {
          this.mergeInvited(members)
          this.invitedGuest.set(picked.name)
          this.isInvitingGuest.set(false)
          this.saved.emit()
        },
        error: (err: HttpErrorResponse) => {
          this.isInvitingGuest.set(false)
          this.errorMessage.set(
            err.status === 400
              ? 'Acknowledge what the guest will read before inviting.'
              : (err.error?.message ?? 'The guest could not be invited.')
          )
        },
      })
  }

  /**
   * Takes the people the invitation added into the roster, as already saved: the unsaved edits of the other rows are kept,
   * and the next Save does not send the guest again.
   */
  private mergeInvited(members: readonly MemberItem[]): void {
    const known = new Set(this.roster().map((entry) => entry.userId))
    const added = toRoster(members.filter((member) => !known.has(member.id)))
    if (added.length === 0) return
    this.originalRoster = [...this.originalRoster, ...added]
    this.roster.update((current) => [...current, ...added])
  }
}
