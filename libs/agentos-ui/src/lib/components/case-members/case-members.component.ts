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
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { MemberItem, MemberItemRoleEnum, UserMembershipRoleRoleEnum } from '@whoz-oss/agentos-api-client'
import {
  AutocompleteInputComponent,
  AutocompleteItem,
  ConfirmDialogComponent,
  CopyButtonComponent,
} from '@whoz-oss/design-system'
import { forkJoin, of } from 'rxjs'
import { catchError } from 'rxjs/operators'
import { CaseMemberUpdateEntry, CaseMemberStateService } from '../../services/case-member-state.service'
import { UserStateService } from '../../services/user-state.service'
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

/**
 * CaseMembersComponent — presentational panel to manage a case’s ADMIN/MEMBER roster.
 *
 * Rendered inside the right-side drawer of CaseChatComponent (alongside ExchangeShell).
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
 */
@Component({
  selector: 'agentos-case-members',
  imports: [AutocompleteInputComponent, ConfirmDialogComponent, CopyButtonComponent, LowerCasePipe],
  templateUrl: './case-members.component.html',
  styleUrl: './case-members.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class CaseMembersComponent {
  private readonly destroyRef = inject(DestroyRef)
  private readonly memberState = inject(CaseMemberStateService)
  private readonly userState = inject(UserStateService)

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

  /** Candidate pool for the autocomplete — the members of the case's namespace. */
  private readonly candidateUsers = signal<MemberCandidate[]>([])

  protected readonly memberDataSource = new NamespaceMemberAutocompleteDataSource(
    () => this.candidateUsers(),
    () => new Set(this.selectedMembers().map((m) => m.userId))
  )

  constructor() {
    effect(() => {
      this.caseId() // tracked — re-runs when caseId changes
      untracked(() => this.loadData()) // untracked — signal writes inside are permitted
    })
  }

  private loadData(): void {
    this.isLoading.set(true)
    this.errorMessage.set(null)

    // The current user marks the read-only self row: make sure it is loaded.
    if (!this.userState.currentUser()) {
      this.userState
        .loadMe()
        .pipe(takeUntilDestroyed(this.destroyRef))
        .subscribe({ error: (err) => console.error('[CaseMembers] Failed to load current user', err) })
    }

    this.loadMembersAndCandidates()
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

    forkJoin({
      members: this.memberState.listMembers(this.caseId()),
      candidates: candidates$,
    })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: ({ members, candidates }) => {
          this.applyMembers(members)
          this.candidateUsers.set(candidates)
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

  protected setMemberRole(userId: string, event: Event): void {
    const role = (event.target as HTMLSelectElement).value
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

    if (toUpsert.length === 0 && toRemove.length === 0) {
      this.isSubmitting.set(false)
      this.closeRequested.emit()
      return
    }

    const updateEntries: CaseMemberUpdateEntry[] = [
      ...toUpsert.map((entry) => ({ userId: entry.userId, role: entry.role as UserMembershipRoleRoleEnum })),
      ...toRemove.map((userId) => ({ userId })),
    ]

    this.memberState
      .updateMembers(this.caseId(), updateEntries)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (refreshed) => {
          this.applyMembers(refreshed)
          this.isSubmitting.set(false)
          this.closeRequested.emit()
        },
        error: (err: HttpErrorResponse) => {
          this.isSubmitting.set(false)
          this.errorMessage.set(this.describeError(err))
        },
      })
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
