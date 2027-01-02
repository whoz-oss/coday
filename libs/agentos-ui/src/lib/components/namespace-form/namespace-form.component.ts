import { ChangeDetectionStrategy, Component, computed, DestroyRef, effect, inject, OnInit, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import {
  AbstractControl,
  FormControl,
  FormGroup,
  ReactiveFormsModule,
  ValidationErrors,
  Validators,
} from '@angular/forms'
import { ActivatedRoute, Router } from '@angular/router'
import { AdminCaseListing, Namespace, NamespaceControllerService } from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT } from '@whoz-oss/design-system'
import { UsageConfigurationService } from '../../services/usage-configuration.service'
import { UserStateService } from '../../services/user-state.service'
import {
  ConfirmationDelegation,
  ConfirmationDelegationMode,
  formatToolPatterns,
  isToolPattern,
  NAMESPACE_DELEGATION_OPTIONS,
  parseToolPatterns,
} from '../../services/confirmation-delegation.models'
import { absolutePathValidator } from './absolute-path.validator'

/**
 * The namespace as the form reads and writes it: the generated `Namespace` plus the confirmation delegation, which the
 * generated client only carries once `agentos-service:regenerate` has run.
 */
type NamespaceWithDelegation = Namespace & { confirmationDelegation?: ConfirmationDelegation | null }

/** Refuses a list of tool patterns in which one is malformed; empty is valid (every tool). */
function toolPatternsValidator(control: AbstractControl): ValidationErrors | null {
  const bad = parseToolPatterns(String(control.value ?? '')).filter((pattern) => !isToolPattern(pattern))
  return bad.length > 0 ? { toolPattern: bad } : null
}

/** The backend stores the maximum tool rounds as an int32 and refuses anything below 1. */
const MAX_TOOL_ROUNDS_MIN = 1
const MAX_TOOL_ROUNDS_MAX = 2_147_483_647

/**
 * What the "Cases visible to admins" select holds: an empty string for the default (an absent override, which the
 * backend reads as "inherit the platform default"), else the override itself.
 */
export type AdminCaseListingChoice = AdminCaseListing | ''

/** The choices of the select, in display order. The first one, the default, carries the empty value. */
export const ADMIN_CASE_LISTING_OPTIONS: ReadonlyArray<{ value: AdminCaseListingChoice; label: string }> = [
  { value: '', label: 'Default' },
  { value: AdminCaseListing.OWN, label: 'Their own cases' },
  { value: AdminCaseListing.SWITCH, label: 'Their own, with a switch to see all' },
  { value: AdminCaseListing.ALL, label: 'All cases of the namespace' },
]

/**
 * NamespaceFormComponent — full-page create / edit form for a namespace.
 *
 * Mode is determined by the presence of `:namespaceId` in the route params:
 * - `/agentos/namespaces/new`                  → create mode
 * - `/agentos/:namespaceId/edit`              → edit mode (loads existing data), rendered inside the
 *                                                namespace settings layout (the id comes from the parent route)
 *
 * On success, navigates back to /agentos/namespaces.
 */
@Component({
  selector: 'agentos-namespace-form',
  imports: [ReactiveFormsModule, DS_PAGE_KIT],
  templateUrl: './namespace-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NamespaceFormComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly namespaceController = inject(NamespaceControllerService)
  private readonly destroyRef = inject(DestroyRef)
  private readonly usageConfiguration = inject(UsageConfigurationService)
  private readonly userState = inject(UserStateService)

  /**
   * Where the shared files of a namespace live is a host-level decision: the server refuses a change from anyone
   * but a super-admin (403). Others see the stored value, read-only, and the form sends it back untouched.
   */
  protected readonly canEditSharedExchangePath = computed(() => this.userState.currentUser()?.isAdmin === true)

  protected readonly sharedExchangePathHint = computed(() =>
    this.canEditSharedExchangePath()
      ? 'Absolute path of a folder on the server that holds the files shared by the namespace. Leave empty for the default location.'
      : 'Only a super-admin can change this folder.'
  )

  /** Shows what an empty threshold inherits. Display only: the default is never written to the namespace. */
  protected readonly runCostThresholdPlaceholder = computed(() => {
    const platform = this.usageConfiguration.runCostThreshold()
    if (!this.usageConfiguration.enabled()) return 'Optional maximum cost per run (e.g. 0.50)'
    return platform === null ? 'No platform limit' : `Platform default: ${platform}`
  })

  protected readonly runCostThresholdHint = computed(() => {
    const inherit = 'Leave empty to inherit the platform default'
    const platform = this.usageConfiguration.runCostThreshold()
    switch (this.usageConfiguration.state()) {
      case 'enabled':
        return platform === null ? `${inherit}: no limit.` : `${inherit} (${platform}).`
      case 'disabled':
        return `${inherit}. Cost limits are inactive while usage tracking is disabled.`
      default:
        return `${inherit}.`
    }
  })

  protected readonly form = new FormGroup({
    name: new FormControl<string>('', {
      nonNullable: true,
      validators: [Validators.required, Validators.minLength(1)],
    }),
    description: new FormControl<string>('', { nonNullable: true }),
    configPath: new FormControl<string>('', { nonNullable: true }),
    sharedExchangePath: new FormControl<string>('', {
      nonNullable: true,
      validators: [absolutePathValidator(() => this.canEditSharedExchangePath())],
    }),
    externalId: new FormControl<string>('', { nonNullable: true }),
    defaultAgentName: new FormControl<string>('', { nonNullable: true }),
    runCostThreshold: new FormControl<number | null>(null),
    // Empty inherits the server default. Validators only fire on a value, so empty stays valid.
    maxToolRounds: new FormControl<number | null>(null, {
      validators: [
        Validators.min(MAX_TOOL_ROUNDS_MIN),
        Validators.max(MAX_TOOL_ROUNDS_MAX),
        Validators.pattern(/^\d+$/),
      ],
    }),
    adminCaseListing: new FormControl<AdminCaseListingChoice>('', { nonNullable: true }),
    // Empty inherits the platform default. Read when an answer is given, so a change applies to pending confirmations.
    confirmationDelegationMode: new FormControl<ConfirmationDelegationMode | ''>('', { nonNullable: true }),
    confirmationDelegationTools: new FormControl<string>('', { nonNullable: true, validators: [toolPatternsValidator] }),
  })

  protected get nameControl() {
    return this.form.controls.name
  }

  protected get descriptionControl() {
    return this.form.controls.description
  }

  protected get configPathControl() {
    return this.form.controls.configPath
  }

  protected get sharedExchangePathControl() {
    return this.form.controls.sharedExchangePath
  }

  protected get externalIdControl() {
    return this.form.controls.externalId
  }

  protected get defaultAgentNameControl() {
    return this.form.controls.defaultAgentName
  }

  protected get runCostThresholdControl() {
    return this.form.controls.runCostThreshold
  }

  protected get maxToolRoundsControl() {
    return this.form.controls.maxToolRounds
  }

  protected get adminCaseListingControl() {
    return this.form.controls.adminCaseListing
  }

  protected readonly adminCaseListingOptions = ADMIN_CASE_LISTING_OPTIONS

  protected get confirmationDelegationModeControl() {
    return this.form.controls.confirmationDelegationMode
  }

  protected get confirmationDelegationToolsControl() {
    return this.form.controls.confirmationDelegationTools
  }

  protected readonly confirmationDelegationOptions = NAMESPACE_DELEGATION_OPTIONS

  /** The list of tools only means something when administrators (or each case) may answer: hidden otherwise. */
  protected readonly showsDelegationTools = signal(false)

  /**
   * `type="number"` reports an empty value for anything it cannot parse ("1O0", "--50", "1e"), and the
   * number accessor then stores null, which this control reads as "inherit the server default". Without
   * this flag a mistyped cap would silently clear an existing override, so `validity.badInput` is what
   * tells an unparseable entry from a deliberately emptied field.
   */
  protected readonly maxToolRoundsUnparsable = signal(false)

  protected onMaxToolRoundsInput(event: Event): void {
    this.maxToolRoundsUnparsable.set((event.target as HTMLInputElement).validity.badInput)
  }

  protected readonly isEditMode = signal(false)
  protected readonly isSubmitting = signal(false)
  protected readonly isLoading = signal(false)

  /** Kept for the update payload (preserves server-side fields). */
  private existingNamespace: Namespace | null = null

  constructor() {
    effect(() => {
      this.canEditSharedExchangePath()
      this.sharedExchangePathControl.updateValueAndValidity()
    })
    this.confirmationDelegationModeControl.valueChanges
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe((mode) => this.showsDelegationTools.set(mode === 'ALLOW' || mode === 'PER_CASE'))
  }

  ngOnInit(): void {
    if (!this.userState.currentUser()) {
      this.userState
        .loadMe()
        .pipe(takeUntilDestroyed(this.destroyRef))
        .subscribe({ error: () => undefined })
    }
    const namespaceId =
      this.route.snapshot.paramMap.get('namespaceId') ?? this.route.parent?.snapshot.paramMap.get('namespaceId')
    if (namespaceId) {
      this.isEditMode.set(true)
      this.loadNamespace(namespaceId)
    }
  }

  private loadNamespace(id: string): void {
    this.isLoading.set(true)
    this.namespaceController
      .getByIdNamespace(id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (ns) => {
          this.existingNamespace = ns
          this.nameControl.setValue(ns.name)
          this.descriptionControl.setValue(ns.description ?? '')
          this.configPathControl.setValue(ns.configPath ?? '')
          this.sharedExchangePathControl.setValue(ns.sharedExchangePath ?? '')
          this.externalIdControl.setValue(ns.externalId ?? '')
          this.defaultAgentNameControl.setValue(ns.defaultAgentName ?? '')
          this.runCostThresholdControl.setValue(ns.runCostThreshold ?? null)
          this.maxToolRoundsControl.setValue(ns.maxToolRounds ?? null)
          this.adminCaseListingControl.setValue(ns.adminCaseListing ?? '')
          const delegation = (ns as NamespaceWithDelegation).confirmationDelegation
          this.confirmationDelegationModeControl.setValue(delegation?.mode ?? '')
          this.confirmationDelegationToolsControl.setValue(formatToolPatterns(delegation?.allowedTools))
          this.isLoading.set(false)
        },
        error: () => {
          this.isLoading.set(false)
          this.navigateBack()
        },
      })
  }

  protected submit(): void {
    if (this.form.invalid || this.maxToolRoundsUnparsable() || this.isSubmitting()) return

    this.isSubmitting.set(true)

    const payload: NamespaceWithDelegation = {
      ...this.existingNamespace,
      name: this.nameControl.value.trim(),
      description: this.descriptionControl.value.trim() || undefined,
      configPath: this.configPathControl.value.trim() || undefined,
      externalId: this.externalIdControl.value.trim() || undefined,
      defaultAgentName: this.defaultAgentNameControl.value.trim() || undefined,
      runCostThreshold: this.runCostThresholdControl.value ?? undefined,
      // Always set, even when undefined: it overrides the value spread from the loaded namespace, so an
      // emptied field is sent as absent, which is how the backend clears the override on PUT. An
      // untouched field still carries the loaded value, so an unrelated edit never wipes it.
      maxToolRounds: this.maxToolRoundsControl.value ?? undefined,
      // Same rule: the default is sent as absent (the backend clears the override), any other choice as itself.
      adminCaseListing: this.adminCaseListingControl.value || undefined,
      // Same rule: the default is sent as absent, which the backend reads as "inherit the platform default".
      confirmationDelegation: this.delegationPayload(),
      // Only a super-admin sends the field. For anyone else the loaded value, spread above, goes back unchanged.
      ...(this.canEditSharedExchangePath() ? { sharedExchangePath: this.sharedExchangePathPayload() } : {}),
    }

    const call$ = this.isEditMode()
      ? this.namespaceController.updateNamespace(this.existingNamespace!.id ?? '', payload)
      : this.namespaceController.createNamespace(payload)

    call$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: () => this.navigateBack(),
      error: () => this.isSubmitting.set(false),
    })
  }

  /** On PUT an absent value clears the setting. DISALLOW carries no tools: there is nobody to list them for. */
  private delegationPayload(): ConfirmationDelegation | undefined {
    const mode = this.confirmationDelegationModeControl.value
    if (!mode) return undefined
    const allowedTools = mode === 'DISALLOW' ? [] : parseToolPatterns(this.confirmationDelegationToolsControl.value)
    return { mode, allowedTools }
  }

  /** On PUT an omitted value keeps the stored path, so clearing an existing one takes a blank string. */
  private sharedExchangePathPayload(): string | undefined {
    const value = this.sharedExchangePathControl.value.trim()
    return value || (this.existingNamespace?.sharedExchangePath ? '' : undefined)
  }

  protected cancel(): void {
    this.navigateBack()
  }

  private navigateBack(): void {
    this.router.navigate(['/agentos/namespaces'])
  }
}
