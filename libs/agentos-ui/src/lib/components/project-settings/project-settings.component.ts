import { HttpErrorResponse } from '@angular/common/http'
import { ChangeDetectionStrategy, Component, computed, DestroyRef, inject, OnInit, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { ActivatedRoute, Router } from '@angular/router'
import {
  ProjectApiService,
  type MemberItem,
  type Project,
  type ProjectUpdateRequest,
  type ProjectVisibility,
} from '@whoz-oss/agentos-api-client'
import {
  AutocompleteInputComponent,
  AutocompleteItem,
  DS_PAGE_KIT,
  MemberRoleOption,
  MemberRowComponent,
} from '@whoz-oss/design-system'
import { GuestCandidateAutocompleteDataSource } from '../case-members/guest-candidate.data-source'
import {
  NamespaceMemberAutocompleteDataSource,
  type MemberCandidate,
} from '../namespace-members/namespace-member.data-source'
import { NamespaceMemberStateService } from '../../services/namespace-member-state.service'
import { ProjectStateService } from '../../services/project-state.service'
import {
  PROJECT_DESCRIPTION_MAX,
  PROJECT_NAME_MAX,
  validateProjectFields,
} from '../new-project-dialog/new-project-dialog.component'
import { hasProjectAdmin, ProjectRosterEntry, rosterDelta, rosterErrorMessage, toRoster } from './project-members.util'

/** What the guests are told they get: the page says it before the invitation, and the server refuses without it. */
export const GUEST_RISK_TEXT =
  'Guests can read every case and every file of this project, including anything the agents took from the ' +
  'namespace files and wrote there.'

/**
 * ProjectSettingsComponent — the page of a project at `/agentos/projects/:projectId` (#2121): its name, description and
 * visibility, its members, and the guests it invites.
 *
 * A project admin (and a namespace admin, who is one of every project of the namespace) edits; any other member reads.
 * A project member must be a member of the namespace: the autocomplete offers the namespace members only, and the
 * server refuses (422) anyone else, pointing to the guest invitation. A guest is invited by their external id, with an
 * explicit acknowledgement of what they will read. A guest is a MEMBER and never an ADMIN.
 *
 * A project is not related to the Coday local project / worktree.
 */
@Component({
  selector: 'agentos-project-settings',
  imports: [AutocompleteInputComponent, DS_PAGE_KIT, MemberRowComponent],
  templateUrl: './project-settings.component.html',
  styleUrl: './project-settings.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProjectSettingsComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly api = inject(ProjectApiService)
  private readonly projects = inject(ProjectStateService)
  private readonly namespaceMembers = inject(NamespaceMemberStateService)

  protected readonly projectId = this.route.snapshot.params['projectId'] as string

  protected readonly project = signal<Project | null>(null)
  protected readonly isLoading = signal(true)
  /** The project is hidden from the caller (404) or the request failed. */
  protected readonly loadError = signal<string | null>(null)

  protected readonly canAdminister = computed(() => this.project()?.canAdminister === true)

  // ── Details ──
  protected readonly name = signal('')
  protected readonly description = signal('')
  protected readonly visibility = signal<ProjectVisibility>('PUBLIC')
  protected readonly detailsError = signal<string | null>(null)
  protected readonly detailsSaving = signal(false)
  protected readonly maxName = PROJECT_NAME_MAX
  protected readonly maxDescription = PROJECT_DESCRIPTION_MAX
  /** The visibility stored on the project: a project that does not say reads as PUBLIC. */
  private readonly savedVisibility = computed<ProjectVisibility>(() => this.project()?.visibility ?? 'PUBLIC')
  protected readonly visibilityDirty = computed(() => this.visibility() !== this.savedVisibility())
  /** True while a public project is being switched to private: its non-members will stop seeing it. */
  protected readonly switchingToPrivate = computed(() => this.visibilityDirty() && this.visibility() === 'PRIVATE')
  protected readonly detailsDirty = computed(() => {
    const project = this.project()
    return (
      !!project &&
      (this.name() !== project.name || this.description() !== (project.description ?? '') || this.visibilityDirty())
    )
  })

  // ── Members ──
  protected readonly roster = signal<ProjectRosterEntry[]>([])
  private originalRoster: ProjectRosterEntry[] = []
  protected readonly membersError = signal<string | null>(null)
  protected readonly membersSaving = signal(false)
  protected readonly memberRoleOptions: ReadonlyArray<MemberRoleOption> = [
    { value: 'MEMBER', label: 'Member' },
    { value: 'ADMIN', label: 'Admin' },
  ]
  protected readonly rosterDirty = computed(() => rosterDelta(this.originalRoster, this.roster()).length > 0)
  protected readonly wouldLockOutAdmins = computed(() => this.roster().length > 0 && !hasProjectAdmin(this.roster()))

  /** The members of the namespace: the only users a project member can be picked from. */
  private readonly namespaceCandidates = signal<MemberCandidate[]>([])
  protected readonly memberDataSource = new NamespaceMemberAutocompleteDataSource(
    () => this.namespaceCandidates(),
    () => new Set(this.roster().map((entry) => entry.userId))
  )

  // ── Guests ──
  protected readonly guestRiskText = GUEST_RISK_TEXT
  protected readonly guestAcknowledged = signal(false)
  protected readonly pickedGuest = signal<AutocompleteItem | null>(null)
  protected readonly guestError = signal<string | null>(null)
  protected readonly guestSaving = signal(false)
  protected readonly invitedGuest = signal<string | null>(null)
  protected readonly guestDataSource = new GuestCandidateAutocompleteDataSource(
    (query) => this.api.searchGuestCandidates(this.projectId, query),
    () => new Set(this.roster().flatMap((entry) => (entry.externalId ? [entry.externalId] : [])))
  )
  protected readonly guests = computed(() => this.roster().filter((entry) => entry.guest))
  protected readonly canInvite = computed(
    () => this.pickedGuest() !== null && this.guestAcknowledged() && !this.guestSaving()
  )

  ngOnInit(): void {
    this.load()
  }

  private load(): void {
    this.isLoading.set(true)
    this.api
      .getById(this.projectId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (project) => {
          this.applyProject(project)
          this.loadMembers()
          this.loadNamespaceCandidates(project.namespaceId)
          this.isLoading.set(false)
        },
        error: (err: HttpErrorResponse) => {
          this.isLoading.set(false)
          this.loadError.set(
            err.status === 404
              ? 'This project does not exist, or you cannot see it.'
              : 'The project could not be loaded.'
          )
        },
      })
  }

  private applyProject(project: Project): void {
    this.project.set(project)
    this.name.set(project.name)
    this.description.set(project.description ?? '')
    this.visibility.set(project.visibility ?? 'PUBLIC')
  }

  private loadMembers(): void {
    this.api
      .getMembers(this.projectId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (members) => this.applyMembers(members),
        error: () => this.membersError.set('The members could not be loaded.'),
      })
  }

  private loadNamespaceCandidates(namespaceId: string): void {
    // The candidates are the members of the namespace; a caller who cannot list them simply gets no suggestion.
    this.namespaceMembers
      .listMembers(namespaceId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (members) => this.namespaceCandidates.set(members),
        error: () => this.namespaceCandidates.set([]),
      })
  }

  private applyMembers(members: MemberItem[]): void {
    const roster = toRoster(members)
    this.originalRoster = roster
    this.roster.set(roster)
  }

  // ── Details ──
  protected onNameInput(event: Event): void {
    this.name.set((event.target as HTMLInputElement).value)
    this.detailsError.set(null)
  }

  protected onDescriptionInput(event: Event): void {
    this.description.set((event.target as HTMLTextAreaElement).value)
    this.detailsError.set(null)
  }

  protected onVisibilityChange(event: Event): void {
    this.visibility.set((event.target as HTMLSelectElement).value === 'PRIVATE' ? 'PRIVATE' : 'PUBLIC')
    this.detailsError.set(null)
  }

  protected saveDetails(): void {
    if (this.detailsSaving() || !this.canAdminister()) return
    const invalid = validateProjectFields(this.name(), this.description())
    if (invalid) {
      this.detailsError.set(invalid)
      return
    }
    this.detailsSaving.set(true)
    this.detailsError.set(null)
    // The visibility goes only when it changed: a page that did not touch it never overwrites it.
    const body: ProjectUpdateRequest = {
      name: this.name().trim(),
      description: this.description().trim() || null,
      ...(this.visibilityDirty() ? { visibility: this.visibility() } : {}),
    }
    this.api
      .update(this.projectId, body)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (project) => {
          this.detailsSaving.set(false)
          this.applyProject(project)
          this.projects.refresh()
        },
        error: (err: HttpErrorResponse) => {
          this.detailsSaving.set(false)
          this.detailsError.set(
            err.status === 409
              ? 'This project name is not available in this namespace.'
              : (err.error?.message ?? 'The project could not be saved.')
          )
        },
      })
  }

  // ── Members ──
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
        // A guest is a MEMBER of the project and never an ADMIN: the server refuses it (422), so it is not offered.
        return { ...entry, role: role === 'ADMIN' && !entry.guest ? 'ADMIN' : 'MEMBER' }
      })
    )
  }

  protected optionsFor(entry: ProjectRosterEntry): ReadonlyArray<MemberRoleOption> {
    return entry.guest ? this.memberRoleOptions.filter((option) => option.value === 'MEMBER') : this.memberRoleOptions
  }

  protected saveMembers(): void {
    if (this.membersSaving() || !this.canAdminister()) return
    if (this.wouldLockOutAdmins()) {
      this.membersError.set('At least one ADMIN must remain on the project. Assign ADMIN to someone before saving.')
      return
    }
    const delta = rosterDelta(this.originalRoster, this.roster())
    if (delta.length === 0) return
    this.membersSaving.set(true)
    this.membersError.set(null)
    this.api
      .updateMembers(
        this.projectId,
        delta.map((entry) => ({ userId: entry.userId, ...(entry.role ? { role: entry.role } : {}) })) as never
      )
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (members) => {
          this.membersSaving.set(false)
          this.applyMembers(members)
          this.projects.refresh()
        },
        error: (err: HttpErrorResponse) => {
          this.membersSaving.set(false)
          this.membersError.set(rosterErrorMessage(err.status, err.error?.message))
        },
      })
  }

  // ── Guests ──
  protected onGuestPicked(item: AutocompleteItem): void {
    this.pickedGuest.set(item)
    this.guestError.set(null)
    this.invitedGuest.set(null)
  }

  protected onAcknowledgementChange(event: Event): void {
    this.guestAcknowledged.set((event.target as HTMLInputElement).checked)
    this.guestError.set(null)
  }

  protected inviteGuest(): void {
    const guest = this.pickedGuest()
    if (!guest || !this.guestAcknowledged() || this.guestSaving() || !this.canAdminister()) return
    this.guestSaving.set(true)
    this.guestError.set(null)
    // The item id of the guest autocomplete is the external id, which is what the invitation takes.
    this.api
      .inviteGuest(this.projectId, { externalId: guest.id, acknowledgedRisk: true })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (members) => {
          this.guestSaving.set(false)
          this.applyMembers(members)
          this.invitedGuest.set(guest.name)
          this.pickedGuest.set(null)
          this.guestAcknowledged.set(false)
          this.projects.refresh()
        },
        error: (err: HttpErrorResponse) => {
          this.guestSaving.set(false)
          this.guestError.set(
            err.status === 400
              ? 'Acknowledge what the guest will read before inviting.'
              : (err.error?.message ?? 'The guest could not be invited.')
          )
        },
      })
  }

  /** The link a guest is sent: the project, in the shell that lists its cases. */
  protected readonly projectLink = computed(() => {
    const project = this.project()
    if (!project) return null
    return `${window.location.origin}/agentos/home?ns=${project.namespaceId}&project=${project.id}`
  })

  protected backToProject(): void {
    const project = this.project()
    if (project)
      void this.router.navigate(['/agentos/home'], { queryParams: { ns: project.namespaceId, project: project.id } })
    else void this.router.navigate(['/agentos/home'])
  }
}
