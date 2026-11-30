import { NgTemplateOutlet } from '@angular/common'
import { HttpErrorResponse } from '@angular/common/http'
import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, inject, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms'
import { ActivatedRoute, Router } from '@angular/router'
import { AgentConfig, UserGroupMemberRoleEnum, UserGroupSearchResult } from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT, MemberRoleOption, MemberRowComponent } from '@whoz-oss/design-system'
import { Observable } from 'rxjs'
import { UserGroupStateService } from '../../services/user-group-state.service'
import { computeMemberDiff, memberLabel, orderAgentsForGroup } from './user-group-form.util'

/** A user currently selected as a member, with a display label and their role in the group. */
interface SelectedMember {
  externalId: string
  label: string
  email?: string
  role: UserGroupMemberRoleEnum
}

/** Max name length — mirrors the backend @Size(max = 250) on UserGroupCreateRequest. */
const MAX_NAME_LENGTH = 250

/**
 * UserGroupFormComponent — full-page create / edit form for a user group.
 *
 * Namespace-scoped only (no platform mode). Mode is driven by the presence of `:userGroupId`:
 * - /:namespaceId/user-groups/new              → create
 * - /:namespaceId/user-groups/:userGroupId/edit → edit
 *
 * The form manages the group name, its deployed agents (a grouped checklist of platform +
 * namespace agent configs, which can be shared across multiple groups),
 * and its members (an inline list with a per-member MEMBER/ADMIN role select + a type-ahead over
 * the namespace's users). On submit, member changes are diffed into the add/remove lists and the
 * full ADMIN set is sent as adminExternalIds.
 *
 * Slightly over the ~200-line component guideline: HTTP orchestration is already extracted to
 * UserGroupStateService and pure transforms to user-group-form.util.ts. What remains is the
 * agent- and member-selection handlers, which the template binds to directly and cannot move
 * out without a child-component split not warranted here. Kept as one cohesive form.
 */
@Component({
  selector: 'agentos-user-group-form',
  imports: [NgTemplateOutlet, ReactiveFormsModule, DS_PAGE_KIT, MemberRowComponent],
  templateUrl: './user-group-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class UserGroupFormComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly userGroupState = inject(UserGroupStateService)

  protected readonly namespaceId = this.route.snapshot.params['namespaceId'] as string
  private readonly userGroupId = this.route.snapshot.paramMap.get('userGroupId')
  /** Optional caller-supplied return URL (e.g. the admin console); falls back to the namespace page. */
  private readonly returnTo = this.route.snapshot.queryParamMap.get('returnTo')

  protected readonly isEditMode = signal(false)
  protected readonly isLoading = signal(false)
  protected readonly isSubmitting = signal(false)
  protected readonly errorMessage = signal<string | null>(null)

  protected readonly form = new FormGroup({
    name: new FormControl<string>('', {
      nonNullable: true,
      validators: [Validators.required, Validators.maxLength(MAX_NAME_LENGTH)],
    }),
  })

  protected get nameControl(): FormControl<string> {
    return this.form.controls.name
  }

  // --- Deployed agents ---
  /** Agents of each block, ordered once the group is known: the ones already added first, then A to Z. */
  protected readonly platformAgents = signal<AgentConfig[]>([])
  protected readonly namespaceAgents = signal<AgentConfig[]>([])
  /** The agents as loaded, before ordering; the order is recomputed from these on each load. */
  private loadedPlatformAgents: AgentConfig[] = []
  private loadedNamespaceAgents: AgentConfig[] = []
  protected readonly selectedAgentIds = signal<Set<string>>(new Set())

  // --- Members ---
  protected readonly memberRoleOptions: ReadonlyArray<MemberRoleOption> = [
    { value: 'MEMBER', label: 'Member' },
    { value: 'ADMIN', label: 'Admin' },
  ]
  protected readonly selectedMembers = signal<SelectedMember[]>([])
  protected readonly memberInputValue = signal('')
  protected readonly memberInputError = signal<string | null>(null)
  private originalMemberExternalIds: string[] = []

  ngOnInit(): void {
    this.isEditMode.set(!!this.userGroupId)
    this.loadFormData()
  }

  private loadFormData(): void {
    this.isLoading.set(true)
    this.userGroupState
      .loadFormData(this.namespaceId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: ({ namespaceAgents, platformAgents }) => {
          this.loadedNamespaceAgents = namespaceAgents
          this.loadedPlatformAgents = platformAgents
          // Create mode: nothing is added yet, so each block is simply A to Z.
          this.orderAgentBlocks(new Set())
          if (this.userGroupId) {
            this.loadExistingGroup(this.userGroupId)
          } else {
            this.isLoading.set(false)
          }
        },
        error: (err) => {
          // Don't swallow silently: log so the failed load is diagnosable (#1076), matching
          // loadExistingGroup below.
          console.error('[UserGroupForm] Failed to load form data', err)
          this.isLoading.set(false)
          this.errorMessage.set('Failed to load form data. Please try again.')
        },
      })
  }

  private loadExistingGroup(id: string): void {
    this.userGroupState
      .loadExistingGroup(id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: ({ group, members }) => {
          this.nameControl.setValue(group.name)
          this.selectedAgentIds.set(new Set(group.agentIds))
          // Edit mode: the agents already deployed to the group lead each block. Set before isLoading turns
          // false, so the first render is already in its final order.
          this.orderAgentBlocks(new Set(group.agentIds))
          this.originalMemberExternalIds = members.map((member) => member.externalId)
          this.selectedMembers.set(
            members.map((member) => ({
              externalId: member.externalId,
              label: memberLabel(member),
              email: member.email,
              role: member.role,
            }))
          )
          this.isLoading.set(false)
        },
        error: (err) => {
          // Don't swallow silently: log so the failed load is diagnosable, then leave the
          // half-loaded edit form rather than showing empty fields.
          console.error('[UserGroupForm] Failed to load user group for editing', err)
          this.isLoading.set(false)
          this.navigateBack()
        },
      })
  }

  // ---------------------------------------------------------------------------
  // Agent selection
  // ---------------------------------------------------------------------------

  /**
   * Sets both agent blocks from the loaded lists, with the agents in [addedIds] first. Called once per
   * load, never on a tick, so the rows keep their place while the user works on them.
   */
  private orderAgentBlocks(addedIds: ReadonlySet<string>): void {
    this.platformAgents.set(orderAgentsForGroup(this.loadedPlatformAgents, addedIds))
    this.namespaceAgents.set(orderAgentsForGroup(this.loadedNamespaceAgents, addedIds))
  }

  protected isAgentSelected(agent: AgentConfig): boolean {
    return this.selectedAgentIds().has(agent.id ?? '')
  }

  protected toggleAgent(agent: AgentConfig): void {
    const id = agent.id
    if (!id) return
    const next = new Set(this.selectedAgentIds())
    if (next.has(id)) {
      next.delete(id)
    } else {
      next.add(id)
    }
    this.selectedAgentIds.set(next)
  }

  // ---------------------------------------------------------------------------
  // Member input (free-text externalId entry)
  // ---------------------------------------------------------------------------

  protected onMemberInputChange(value: string): void {
    this.memberInputValue.set(value)
    this.memberInputError.set(null)
  }

  protected addMemberFromInput(): void {
    const externalId = this.memberInputValue().trim()
    if (!externalId) return
    if (this.selectedMembers().some((member) => member.externalId === externalId)) {
      this.memberInputError.set('This member is already in the list.')
      return
    }
    this.selectedMembers.update((members) => [
      ...members,
      { externalId, label: externalId, role: UserGroupMemberRoleEnum.MEMBER },
    ])
    this.memberInputValue.set('')
    this.memberInputError.set(null)
  }

  protected onMemberInputKeydown(event: KeyboardEvent): void {
    if (event.key === 'Enter') {
      event.preventDefault()
      this.addMemberFromInput()
    }
  }

  protected removeMember(externalId: string): void {
    this.selectedMembers.update((members) => members.filter((member) => member.externalId !== externalId))
  }

  protected setMemberRole(externalId: string, role: string): void {
    const nextRole =
      role === UserGroupMemberRoleEnum.ADMIN ? UserGroupMemberRoleEnum.ADMIN : UserGroupMemberRoleEnum.MEMBER
    this.selectedMembers.update((members) =>
      members.map((member) => (member.externalId === externalId ? { ...member, role: nextRole } : member))
    )
  }

  // ---------------------------------------------------------------------------
  // Submit / cancel
  // ---------------------------------------------------------------------------

  protected submit(): void {
    if (this.nameControl.invalid || this.isSubmitting()) return
    this.isSubmitting.set(true)
    this.errorMessage.set(null)

    const name = this.nameControl.value.trim()
    const agentIds = [...this.selectedAgentIds()]
    const selectedMemberIds = this.selectedMembers().map((member) => member.externalId)
    const adminExternalIds = this.selectedMembers()
      .filter((member) => member.role === UserGroupMemberRoleEnum.ADMIN)
      .map((member) => member.externalId)

    const call$ =
      this.isEditMode() && this.userGroupId
        ? this.updateGroup(this.userGroupId, name, agentIds, selectedMemberIds, adminExternalIds)
        : this.createGroup(name, agentIds, selectedMemberIds, adminExternalIds)

    call$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: () => this.navigateBack(),
      error: (err: HttpErrorResponse) => {
        this.isSubmitting.set(false)
        if (err.status === 409) {
          this.errorMessage.set(`A user group named "${name}" already exists in this namespace.`)
        } else if (err.status === 400 || err.status === 422) {
          this.errorMessage.set(err.error?.message ?? 'Invalid user group data.')
        } else {
          this.errorMessage.set('An unexpected error occurred. Please try again.')
        }
      },
    })
  }

  private createGroup(
    name: string,
    agentIds: string[],
    memberExternalIds: string[],
    adminExternalIds: string[]
  ): Observable<UserGroupSearchResult> {
    return this.userGroupState.create({
      namespaceId: this.namespaceId,
      name,
      agentIds,
      memberExternalIdsToAdd: memberExternalIds,
      adminExternalIds,
    })
  }

  private updateGroup(
    id: string,
    name: string,
    agentIds: string[],
    selectedMemberIds: string[],
    adminExternalIds: string[]
  ): Observable<UserGroupSearchResult> {
    const { toAdd, toRemove } = computeMemberDiff(this.originalMemberExternalIds, selectedMemberIds)
    return this.userGroupState.update(id, {
      name,
      agentIds,
      memberExternalIdsToAdd: toAdd,
      memberExternalIdsToRemove: toRemove,
      adminExternalIds,
    })
  }

  protected cancel(): void {
    this.navigateBack()
  }

  private navigateBack(): void {
    if (this.returnTo) {
      this.router.navigateByUrl(this.returnTo)
    } else {
      this.router.navigate(['/agentos', this.namespaceId, 'user-groups'])
    }
  }
}
