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
import { AgentConfig, MemberItem, MemberItemRoleEnum, UserMembershipRoleRoleEnum } from '@whoz-oss/agentos-api-client'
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
  SpinnerComponent,
} from '@whoz-oss/design-system'
import { forkJoin, from, of } from 'rxjs'
import { catchError, map, switchMap, tap } from 'rxjs/operators'
import { AgentStateService } from '../../services/agent-state.service'
import { CaseAgentRoomStateService } from '../../services/case-agent-room-state.service'
import { CaseInvitedAgent, MAX_INVITED_AGENTS } from '../../services/case-agent-room.models'
import { CaseConfirmationDelegationComponent } from '../case-confirmation-delegation/case-confirmation-delegation.component'
import { sameAgentNames } from '../../services/case-agent-room.utils'
import { CaseMemberUpdateEntry, CaseMemberStateService } from '../../services/case-member-state.service'
import { gravatarUrl } from '../../services/gravatar.utils'
import { UserStateService } from '../../services/user-state.service'
import { avatarUrlsOf, hueOf, initialsOf } from '../case-chat/case-presence'
import {
  MemberCandidate,
  NamespaceMemberAutocompleteDataSource,
} from '../namespace-members/namespace-member.data-source'
import {
  computeMemberDiff,
  hasAtLeastOneAdmin,
  MemberRoleEntry,
  memberLabel,
} from '../namespace-members/namespace-members.util'
import { CaseAgentAutocompleteDataSource } from './case-agent.data-source'
import { GuestCandidateAutocompleteDataSource } from './guest-candidate.data-source'

/** A member currently in the list, with a display label and their (exclusive) role. */
interface SelectedMember {
  userId: string
  /** External id of the user: what the guest list excludes from the guest suggestions. */
  externalId?: string
  label: string
  email?: string
  role: MemberItemRoleEnum
  /** Holds no role on the case's namespace: a MEMBER-only guest, who cannot be made ADMIN. */
  guest: boolean
}

/** Size of the avatars of the rows, in CSS pixels (Gravatar is requested at twice that). */
const AVATAR_SIZE = 22

/**
 * CaseMembersComponent — the Participants panel: manages a case’s ADMIN/MEMBER roster, its guests and its agents.
 *
 * Rendered in a `ds-side-panel` (same frame as the Files panel), inside the right-side drawer of CaseChatComponent
 * (alongside ExchangeShell). Save and Cancel are in the footer of the panel.
 * Receives [caseId] as input; emits (closeRequested) when done or cancelled.
 *
 * The roster is shown in two lists. The Members (people of the case's namespace) are EXCLUSIVE (ADMIN xor MEMBER xor
 * absent), each row has a single role <select>. Any case admin can add a member. The candidate pool is the members of
 * the case's namespace ([namespaceId]) for everyone, super-admins included, which is the boundary the backend enforces.
 *
 * Somebody outside the namespace is a guest and is listed apart, in the Guests list, read-only as MEMBER and removable.
 * A guest is invited by picking them in an autocomplete that searches every user of the platform (server side, only
 * people who would be guests and are not on the case yet). A guest is a MEMBER who can read the case and chat with its
 * people, but cannot address an agent nor see the namespace files. The invitation goes through a confirmation that
 * states what the guest will see, since anything the agents took from the namespace files into the case is visible
 * to them. A guest cannot be given the Admin role.
 *
 * The third list, Agents, is the "room" of the case: the agents invited to listen to the discussion silently and raise
 * their hand when they spot a risk or a blind spot. They are picked among the agents the user may use in the namespace,
 * and saved with the roster: only what changed is sent (the members, the agents, or both).
 */
@Component({
  selector: 'agentos-case-members',
  imports: [
    AutocompleteInputComponent,
    ButtonDirective,
    CaseConfirmationDelegationComponent,
    ConfirmDialogComponent,
    CopyButtonComponent,
    EmptyStateComponent,
    LowerCasePipe,
    MemberRowComponent,
    NoticeComponent,
    PanelSectionComponent,
    SidePanelComponent,
    SpinnerComponent,
  ],
  templateUrl: './case-members.component.html',
  styleUrl: './case-members.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class CaseMembersComponent {
  private readonly destroyRef = inject(DestroyRef)
  private readonly memberState = inject(CaseMemberStateService)
  private readonly userState = inject(UserStateService)
  private readonly agentRoom = inject(CaseAgentRoomStateService)
  private readonly agentState = inject(AgentStateService)

  /** Link to the case, to give to a guest: they cannot find it in a list, the namespace not being theirs. */
  protected get caseLink(): string {
    return window.location.href
  }
  readonly caseId = input.required<string>()
  /** Namespace the case belongs to — source of the invitation candidates. */
  readonly namespaceId = input.required<string>()

  /** Emitted when the user saves or cancels — the parent closes the panel. */
  readonly closeRequested = output<void>()

  /** Id of the currently authenticated user — their row is read-only (no role change, no remove). */
  protected readonly currentUserId = this.userState.currentUser

  protected readonly isLoading = signal(false)
  protected readonly isSubmitting = signal(false)
  protected readonly errorMessage = signal<string | null>(null)

  protected readonly selectedMembers = signal<SelectedMember[]>([])
  /** The people of the namespace on the case: the Members list. */
  protected readonly members = computed(() => this.selectedMembers().filter((m) => !m.guest))
  /** The people outside the namespace on the case: the Guests list. */
  protected readonly guests = computed(() => this.selectedMembers().filter((m) => m.guest))
  private originalMembers: MemberRoleEntry[] = []

  /** Gravatar of each person of the roster, by user id, where one can be computed: the initials show otherwise. */
  private readonly avatars = toSignal(
    toObservable(this.selectedMembers).pipe(
      switchMap((members) =>
        from(
          avatarUrlsOf(
            members.map((m) => ({ id: m.userId, email: m.email ?? '' })),
            (email) => gravatarUrl(email, AVATAR_SIZE)
          )
        )
      )
    ),
    { initialValue: new Map<string, string>() }
  )

  protected avatarOf(userId: string): string | null {
    return this.avatars().get(userId) ?? null
  }

  /** The roles a namespace member can be given. */
  protected readonly roleOptions: MemberRoleOption[] = [
    { value: 'MEMBER', label: 'Member' },
    { value: 'ADMIN', label: 'Admin' },
  ]

  /** The avatar of an invited agent. */
  protected readonly agentAvatar: MemberAvatar = { kind: 'agent' }

  /** The avatar of a person: their photo or initials, framed in the colour of their avatar in the conversation. */
  protected personAvatar(userId: string, label: string): MemberAvatar {
    return this.personAvatars().get(userId) ?? this.buildPersonAvatar(userId, label)
  }

  // One stable object per person, so that a row is not given a new avatar on every check.
  private readonly personAvatars = computed(
    () =>
      new Map(
        this.selectedMembers().map(
          (m) => [m.userId, this.buildPersonAvatar(m.userId, m.label)] as [string, MemberAvatar]
        )
      )
  )

  private buildPersonAvatar(userId: string, label: string): MemberAvatar {
    return { kind: 'person', src: this.avatarOf(userId), initials: this.initials(label), hue: this.hue(userId) }
  }

  protected initials(label: string): string {
    return initialsOf(label) || '?'
  }

  protected hue(userId: string): number {
    return hueOf(userId)
  }

  /** Candidate pool for the autocomplete — the members of the case's namespace. */
  private readonly candidateUsers = signal<MemberCandidate[]>([])

  protected readonly memberDataSource = new NamespaceMemberAutocompleteDataSource(
    () => this.candidateUsers(),
    () => new Set(this.selectedMembers().map((m) => m.userId))
  )

  // ---------------------------------------------------------------------------
  // Invited agents (the room)
  // ---------------------------------------------------------------------------

  /** The agents invited into the case, as edited and not saved yet. */
  protected readonly selectedAgents = signal<CaseInvitedAgent[]>([])
  private originalAgentNames: string[] = []

  /** The agents the user may invite: the effective agents of the namespace. */
  private readonly candidateAgents = signal<AgentConfig[]>([])

  protected readonly agentDataSource = new CaseAgentAutocompleteDataSource(
    () => this.candidateAgents(),
    () => new Set(this.selectedAgents().map((agent) => agent.name))
  )

  protected readonly maxInvitedAgents = MAX_INVITED_AGENTS
  protected readonly agentLimitReached = computed(() => this.selectedAgents().length >= MAX_INVITED_AGENTS)

  protected onAgentSelected(item: AutocompleteItem): void {
    if (this.agentLimitReached() || this.selectedAgents().some((agent) => agent.name === item.id)) return
    this.selectedAgents.update((agents) => [...agents, { name: item.id, description: item.description ?? null }])
  }

  protected removeAgent(name: string): void {
    this.selectedAgents.update((agents) => agents.filter((agent) => agent.name !== name))
  }

  private applyAgents(agents: CaseInvitedAgent[]): void {
    this.originalAgentNames = agents.map((agent) => agent.name)
    this.selectedAgents.set(agents)
  }

  constructor() {
    effect(() => {
      this.caseId() // tracked — re-runs when caseId changes
      untracked(() => this.loadData()) // untracked — signal writes inside are permitted
    })
  }

  private loadData(): void {
    this.isLoading.set(true)
    this.errorMessage.set(null)

    // The current user marks the read-only self row, and the agents the user may invite are resolved from their
    // identity (AgentStateService reads it synchronously): load it first, and load the rest once it is known.
    const currentUser$ = this.userState.currentUser() ? of(this.userState.currentUser()) : this.userState.loadMe()

    currentUser$
      .pipe(
        catchError((err) => {
          console.error('[CaseMembers] Failed to load current user', err)
          return of(null)
        }),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe(() => this.loadMembersAndCandidates())
  }

  private loadMembersAndCandidates(): void {
    // A failing candidate load (e.g. 404 for a case admin outside the namespace) must not break
    // the panel: the roster stays editable, the autocomplete is just empty.
    const candidates$ = this.memberState.listNamespaceMembers(this.namespaceId()).pipe(
      catchError((err) => {
        console.warn('[CaseMembers] Failed to load invitation candidates', err)
        return of([] as MemberCandidate[])
      })
    )

    // The room is an addition to the roster: a failing read (an older server, a missing right) leaves the panel usable
    // with no agents, never blocks the members.
    const invitedAgents$ = this.agentRoom.listAgents(this.caseId()).pipe(
      catchError((err) => {
        console.warn('[CaseMembers] Failed to load the invited agents', err)
        return of([] as CaseInvitedAgent[])
      })
    )
    const agentCandidates$ = this.agentState.listEffective(this.namespaceId()).pipe(
      catchError((err) => {
        console.warn('[CaseMembers] Failed to load the agents that can be invited', err)
        return of([] as AgentConfig[])
      })
    )

    forkJoin({
      members: this.memberState.listMembers(this.caseId()),
      candidates: candidates$,
      invitedAgents: invitedAgents$,
      agentCandidates: agentCandidates$,
    })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: ({ members, candidates, invitedAgents, agentCandidates }) => {
          this.applyMembers(members)
          this.candidateUsers.set(candidates)
          this.applyAgents(invitedAgents)
          this.candidateAgents.set(agentCandidates)
          this.isLoading.set(false)
        },
        error: (err) => {
          console.error('[CaseMembers] Failed to load case members', err)
          this.isLoading.set(false)
          this.errorMessage.set('Failed to load case members. Please try again.')
        },
      })
  }

  private applyMembers(members: MemberItem[]): void {
    this.originalMembers = members.map((m) => ({ userId: m.id, role: m.role }))
    this.selectedMembers.set(
      members.map((m) => ({
        userId: m.id,
        externalId: m.externalId,
        label: memberLabel(m),
        email: m.email,
        role: m.role,
        guest: m.guest === true,
      }))
    )
  }

  // ---------------------------------------------------------------------------
  // Guest invitation (somebody outside the namespace)
  // ---------------------------------------------------------------------------

  /** Suggestions of the guest autocomplete: a server-side search over the users of the platform. */
  protected readonly guestDataSource = new GuestCandidateAutocompleteDataSource(
    (query) => this.memberState.searchGuestCandidates(this.caseId(), query),
    () => new Set(this.guests().map((g) => g.externalId ?? ''))
  )
  /** The suggestion picked, whose invitation waits for the confirmation of the warning. */
  protected readonly pendingGuest = signal<AutocompleteItem | null>(null)
  protected readonly confirmingGuest = signal(false)
  protected readonly isInvitingGuest = signal(false)
  /** Email of the guest just added, for the hint that offers the link of the case. */
  protected readonly invitedGuest = signal<string | null>(null)

  protected readonly hasGuests = computed(() => this.guests().length > 0)

  /** What the admin is told before inviting, with the email in it. The risk is stated as the ticket words it. */
  protected readonly guestWarning = computed(
    () =>
      `${this.pendingGuest()?.description || this.pendingGuest()?.name || ''} is not a member of this namespace. As a ` +
      'guest, they will be able to read the whole conversation of this case and its case files, and to post messages ' +
      'to the people of the case. They will not see the namespace files and cannot address an agent. Be aware that ' +
      'anything the agents took from the namespace files and wrote into this conversation or into the case files, ' +
      'before you share it or after, will be visible to them.'
  )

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
    if (!picked || this.isInvitingGuest()) return
    const email = picked.description || picked.name
    this.isInvitingGuest.set(true)
    this.errorMessage.set(null)
    this.invitedGuest.set(null)
    this.memberState
      .inviteGuest(this.caseId(), picked.id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (members) => {
          this.mergeInvited(members)
          this.invitedGuest.set(email)
          this.isInvitingGuest.set(false)
        },
        error: (err: HttpErrorResponse) => {
          this.isInvitingGuest.set(false)
          this.errorMessage.set(this.describeGuestError(err))
        },
      })
  }

  /**
   * Takes the people the invitation added into the roster, as already saved: the unsaved edits of the other rows
   * are kept, and the next Save does not send the guest again.
   */
  private mergeInvited(members: MemberItem[]): void {
    const known = new Set(this.selectedMembers().map((m) => m.userId))
    const added = members.filter((m) => !known.has(m.id))
    if (added.length === 0) return
    this.originalMembers = [...this.originalMembers, ...added.map((m) => ({ userId: m.id, role: m.role }))]
    this.selectedMembers.update((current) => [
      ...current,
      ...added.map((m) => ({
        userId: m.id,
        externalId: m.externalId,
        label: memberLabel(m),
        email: m.email,
        role: m.role,
        guest: m.guest === true,
      })),
    ])
  }

  private describeGuestError(err: HttpErrorResponse): string {
    if (err.status === 400 || err.status === 422) {
      return err.error?.message ?? 'This person cannot be invited. Check their email, then try again.'
    }
    if (err.status === 403) {
      return 'You do not have permission to change who has access to this case — only a case admin can.'
    }
    return 'An unexpected error occurred while inviting the guest. Please try again.'
  }

  // ---------------------------------------------------------------------------
  // Member selection
  // ---------------------------------------------------------------------------

  protected onMemberSelected(item: AutocompleteItem): void {
    if (this.selectedMembers().some((m) => m.userId === item.id)) return
    this.selectedMembers.update((members) => [
      ...members,
      { userId: item.id, label: item.name, email: item.description, role: MemberItemRoleEnum.MEMBER, guest: false },
    ])
  }

  protected removeMember(userId: string): void {
    this.selectedMembers.update((members) => members.filter((m) => m.userId !== userId))
  }

  protected setMemberRole(userId: string, role: string): void {
    const nextRole = role === MemberItemRoleEnum.ADMIN ? MemberItemRoleEnum.ADMIN : MemberItemRoleEnum.MEMBER
    this.selectedMembers.update((members) => members.map((m) => (m.userId === userId ? { ...m, role: nextRole } : m)))
  }

  /** True when the edited roster would leave the case with zero ADMIN — blocks submit. */
  protected readonly wouldLockOutAdmins = computed(() => !hasAtLeastOneAdmin(this.selectedMembers()))

  // ---------------------------------------------------------------------------
  // Submit / cancel
  // ---------------------------------------------------------------------------

  protected submit(): void {
    if (this.isSubmitting()) return

    if (this.wouldLockOutAdmins()) {
      this.errorMessage.set('At least one ADMIN must remain on the case. Assign ADMIN to someone before saving.')
      return
    }

    this.isSubmitting.set(true)
    this.errorMessage.set(null)

    const { toUpsert, toRemove } = computeMemberDiff(
      this.originalMembers,
      this.selectedMembers().map((m) => ({ userId: m.userId, role: m.role }))
    )
    const membersChanged = toUpsert.length > 0 || toRemove.length > 0
    const agentNames = this.selectedAgents().map((agent) => agent.name)
    const agentsChanged = !sameAgentNames(this.originalAgentNames, agentNames)

    if (!membersChanged && !agentsChanged) {
      this.isSubmitting.set(false)
      this.closeRequested.emit()
      return
    }

    const updateEntries: CaseMemberUpdateEntry[] = [
      ...toUpsert.map((entry) => ({ userId: entry.userId, role: entry.role as UserMembershipRoleRoleEnum })),
      ...toRemove.map((userId) => ({ userId })),
    ]

    // Each part is saved on its own and reports its failure as a message, so that one refused part neither cancels
    // the other request in flight nor loses what the other one saved: the panel closes only when both went through.
    const members$ = membersChanged
      ? this.memberState.updateMembers(this.caseId(), updateEntries).pipe(
          tap((refreshed) => this.applyMembers(refreshed)),
          map((): string | null => null),
          catchError((err: HttpErrorResponse) => of(this.describeError(err)))
        )
      : of<string | null>(null)
    const agents$ = agentsChanged
      ? this.agentRoom.updateAgents(this.caseId(), agentNames).pipe(
          tap((refreshed) => this.applyAgents(refreshed)),
          map((): string | null => null),
          catchError((err: HttpErrorResponse) => of(this.describeAgentError(err)))
        )
      : of<string | null>(null)

    forkJoin([members$, agents$])
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe(([membersFailure, agentsFailure]) => {
        this.isSubmitting.set(false)
        const failure = membersFailure ?? agentsFailure
        if (failure) this.errorMessage.set(failure)
        else this.closeRequested.emit()
      })
  }

  private describeAgentError(err: HttpErrorResponse): string {
    if (err.status === 400) {
      return (
        err.error?.message ?? `These agents cannot be invited (at most ${MAX_INVITED_AGENTS}, all available to you).`
      )
    }
    if (err.status === 403) {
      return 'Only a case admin can invite agents into this case.'
    }
    return 'An unexpected error occurred while saving the invited agents. Please try again.'
  }

  private describeError(err: HttpErrorResponse): string {
    if (err.status === 403) {
      return 'You do not have permission to change who has access to this case — only a case admin can.'
    }
    if (err.status === 422) {
      return err.error?.message ?? 'This change was rejected. Check the members and roles, then try again.'
    }
    return 'An unexpected error occurred while saving case members. Please try again.'
  }

  protected cancel(): void {
    this.closeRequested.emit()
  }
}
