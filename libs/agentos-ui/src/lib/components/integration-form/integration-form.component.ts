import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, computed, effect, inject, signal } from '@angular/core'
import { Observable, Subject, catchError, forkJoin, map, of, switchMap } from 'rxjs'
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop'
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms'
import { ActivatedRoute, Router } from '@angular/router'
import {
  AuthSettingDto,
  ConfigFileKindEnum,
  IntegrationConfig,
  IntegrationTypeControllerService,
  IntegrationTypeDescriptor,
} from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT, JsonSchemaFormComponent, JsonSchemaObject } from '@whoz-oss/design-system'
import { AuthSettingConfigStateService } from '../../services/auth-setting-config-state.service'
import { IntegrationConfigStateService, IntegrationScope } from '../../services/integration-config-state.service'
import { NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { injectConfigFile } from '../../services/config-files.service'
import { ConfigFilePanelComponent } from '../config-file-status/config-file-panel.component'
import { ConfigFileTagComponent } from '../config-file-status/config-file-tag.component'
import { SCREAMING_CASE_NAME_HINT, screamingCaseNameValidator } from '../_shared/naming.validators'

const VALID_SCOPES: ReadonlySet<IntegrationScope> = new Set(['platform', 'namespace', 'userOnNs', 'userGlobal'])

/** One entry of the auth-setting dropdown: the option value is the bare name, the label tells where it is defined. */
interface AuthSettingOption {
  value: string
  label: string
}

const SCOPE_LABEL: Readonly<Record<IntegrationScope, string>> = Object.freeze({
  platform: 'Configuration plateforme',
  namespace: 'Configuration du namespace',
  userOnNs: 'Pour moi sur ce namespace',
  userGlobal: 'Pour moi globalement',
})

/**
 * IntegrationFormComponent — full-page create / edit form for an integration config.
 *
 * Mode is determined by the presence of `:integrationId` in the route params:
 * - `/:namespaceId/integrations/new`                       → create mode
 * - `/:namespaceId/integrations/:integrationId/edit`       → edit mode
 *
 * The active scope is driven by the `?scope=` query param (story 6.5):
 *   - `platform`            → fixed for platform routes without a namespace
 *   - `namespace`  (default) → submits to `IntegrationConfigController`
 *   - `userOnNs`             → submits to the unified `IntegrationConfigController` for the current NS
 *   - `userGlobal`           → submits to the unified `IntegrationConfigController` cross-namespace
 *
 * In create mode, an optional `?template=<configId>` query param hydrates the form from the
 * referenced NS-shared config — used by the "Override for me" cross-link from the list page.
 *
 * On success or cancel, navigates back to /:namespaceId/integrations.
 */
@Component({
  selector: 'agentos-integration-form',
  imports: [
    ConfigFilePanelComponent,
    ConfigFileTagComponent,
    DS_PAGE_KIT,
    ReactiveFormsModule,
    JsonSchemaFormComponent,
  ],
  templateUrl: './integration-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class IntegrationFormComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly state = inject(IntegrationConfigStateService)
  private readonly integrationTypeController = inject(IntegrationTypeControllerService)
  private readonly authSettingState = inject(AuthSettingConfigStateService)
  private readonly namespaceRole = inject(NamespaceRoleStateService)

  protected readonly namespaceId: string | undefined = this.route.snapshot.params['namespaceId'] as string | undefined
  /** Where the edited config comes from: its file, a database copy that masks its file, or neither. */
  protected readonly configFile = injectConfigFile(
    this.namespaceId,
    ConfigFileKindEnum.INTEGRATION,
    this.route.snapshot.paramMap.get('integrationId') ?? undefined
  )

  /** True when editing/creating a platform-level integration config (no :namespaceId segment in route). */
  protected readonly isPlatformMode = !this.namespaceId

  /**
   * Whether the current user can write at namespace scope (super-admin OR namespace ADMIN
   * by Neo4j relation, resolved by [NamespaceRoleStateService]). Drives the namespace radio
   * option's disabled state — non-admins cannot pick `scope='namespace'` because the backend
   * would reject the create/update with 403. Defaults to `false` until the lookup resolves;
   * during that window the namespace option stays disabled (safe default — flickers admin
   * options on once the role lands, but never lets a non-admin slip through).
   *
   * In platform mode, always `true` — the page is only accessible to super-admins.
   */
  protected readonly isAdmin = toSignal(
    this.isPlatformMode ? of(true) : this.namespaceRole.isAdminOfNamespace$(this.namespaceId!),
    { initialValue: this.isPlatformMode }
  )

  /**
   * Name loaded from the edited integration or from the `?template=` source. It stays valid even when it is not
   * SCREAMING_UPPER_CASE: integrations are referenced by name (agents, overlay layers), so a rename would break them.
   */
  private grandfatheredName: string | null = null

  protected readonly nameHint = SCREAMING_CASE_NAME_HINT

  protected readonly form = new FormGroup({
    name: new FormControl<string>('', {
      nonNullable: true,
      validators: [
        Validators.required,
        Validators.minLength(1),
        screamingCaseNameValidator(() => this.grandfatheredName),
      ],
    }),
    description: new FormControl<string | null>(null),
    type: new FormControl<string>('', {
      nonNullable: true,
      validators: [Validators.required],
    }),
    scope: new FormControl<IntegrationScope>('namespace', { nonNullable: true }),
    autoGrant: new FormControl<boolean>(false, { nonNullable: true }),
  })

  protected get nameControl() {
    return this.form.controls.name
  }

  protected get descriptionControl() {
    return this.form.controls.description
  }

  protected get typeControl() {
    return this.form.controls.type
  }

  protected get scopeControl() {
    return this.form.controls.scope
  }

  protected get autoGrantControl() {
    return this.form.controls.autoGrant
  }

  protected readonly isEditMode = signal(false)
  protected readonly isSubmitting = signal(false)
  protected readonly isLoading = signal(false)
  protected readonly isExporting = signal(false)

  protected readonly scopeOptions: ReadonlyArray<{ value: IntegrationScope; label: string }> = [
    { value: 'platform', label: SCOPE_LABEL.platform },
    { value: 'namespace', label: SCOPE_LABEL.namespace },
    { value: 'userOnNs', label: SCOPE_LABEL.userOnNs },
    { value: 'userGlobal', label: SCOPE_LABEL.userGlobal },
  ]

  /** Standalone control for authSettingName — kept outside the FormGroup, same pattern as paramsValue. */
  protected readonly authSettingNameControl = new FormControl<string | null>(null)
  protected readonly environmentControl = new FormControl<string | null>(null)
  private readonly environmentValue = toSignal(this.environmentControl.valueChanges, { initialValue: null })
  private readonly environments = toSignal(
    this.state.vm$.pipe(
      map((vm) =>
        vm.namespace
          .filter((row) => row.integrationType === 'ENVIRONMENT' && !row.userId && row.namespaceId === this.namespaceId)
          .map((row) => ({ name: row.name, capability: row.parameters?.capability ?? 'HTTP' }))
      )
    ),
    { initialValue: [] as { name: string; capability: string }[] }
  )
  protected readonly environmentOptions = computed(() => {
    const current = this.environmentValue()
    const names = this.environments()
      .filter((row) => row.capability === this.requiredCapability())
      .map((row) => row.name)
    return current && !names.includes(current) ? [...names, current] : names
  })

  /** Auth setting names that can resolve for the current scope, with the layer(s) defining them. */
  private readonly loadedAuthSettings = signal<AuthSettingOption[]>([])

  /** False while the layers are being fetched, so a saved name is not flagged "not found" prematurely. */
  private readonly authSettingsLoaded = signal(false)

  /** The auth setting name saved on the loaded config, kept visible even if no layer defines it. */
  private readonly savedAuthSettingName = signal<string | null>(null)

  /** Scope changes feed this subject; `switchMap` drops the answer of a superseded load. */
  private readonly authSettingsScope$ = new Subject<IntegrationScope>()

  /** Dropdown options: loaded names, plus the saved one when no visible layer defines it. */
  protected readonly authSettingOptions = computed<AuthSettingOption[]>(() => {
    const options = this.loadedAuthSettings()
    const saved = this.savedAuthSettingName()
    if (!saved || !this.authSettingsLoaded() || options.some((o) => o.value === saved)) return options
    return [...options, { value: saved, label: `${saved} (not found)` }]
  })

  /** Parsed parameters value from ds-json-schema-form */
  protected readonly paramsValue = signal<Record<string, unknown> | null>(null)

  /** Initial params to seed ds-json-schema-form on load */
  protected readonly initialParams = signal<Record<string, unknown> | null>(null)

  /** All known integration type descriptors */
  protected readonly integrationTypes = toSignal(this.integrationTypeController.listTypesIntegrationType(), {
    initialValue: [] as IntegrationTypeDescriptor[],
  })

  /** Currently selected type key as a signal — driven by typeControl value changes */
  private readonly selectedType = toSignal(this.form.controls.type.valueChanges, {
    initialValue: this.form.controls.type.value,
  })

  /** Current scope as a signal, so the auto-grant hint tracks the radio in real time. */
  private readonly scopeValue = toSignal(this.form.controls.scope.valueChanges, {
    initialValue: this.form.controls.scope.value,
  })

  protected readonly requiredCapability = computed(
    () => this.integrationTypes().find((d) => d.type === this.selectedType())?.environmentCapability
  )
  protected readonly canBindEnvironment = computed(
    () => this.scopeValue() === 'namespace' && (!!this.requiredCapability() || !!this.environmentValue())
  )
  protected readonly usesEnvironment = computed(() => this.canBindEnvironment() && !!this.environmentValue())

  /** JSON Schema for the currently selected integration type, or null */
  protected readonly schema = computed<JsonSchemaObject | null>(() => {
    const typeKey = this.selectedType()
    if (!typeKey) return null
    const descriptor = this.integrationTypes().find((d) => d.type === typeKey)
    return (descriptor?.configSchema as JsonSchemaObject) ?? null
  })

  /**
   * Whether the selected type may be auto-granted, straight from its descriptor.
   *
   * The eligible-type list is NOT restated here: the server owns it
   * (`IntegrationTypeConstraints.AUTO_GRANTABLE_TYPES`) and exposes the verdict per type, so
   * adding a type there surfaces the toggle with no front-end change. Offering the checkbox on an
   * ineligible type would also promise something the API answers with 422.
   */
  protected readonly isAutoGrantable = computed<boolean>(() => {
    const typeKey = this.selectedType()
    if (!typeKey) return false
    return this.integrationTypes().find((d) => d.type === typeKey)?.autoGrantable ?? false
  })

  /**
   * Reach of the auto-grant for the scope being edited, used in the checkbox hint.
   *
   * The flag's blast radius is the scope of the configuration carrying it, and "every agent of
   * this environment" is a very different promise from "every agent of this namespace". A generic
   * label would let an administrator arm the broadest of the two without noticing.
   */
  protected readonly autoGrantReach = computed<string>(() => {
    switch (this.scopeValue()) {
      case 'platform':
        return 'every agent of this environment'
      case 'namespace':
        return 'every agent of this namespace'
      default:
        return 'your own runs'
    }
  })

  /** Kept for the update payload (preserves server-side fields like userId). */
  private existingConfig: IntegrationConfig | null = null

  constructor() {
    this.authSettingsScope$
      .pipe(
        switchMap((scope) => this.loadAuthSettingLayers(scope)),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe((layers) => {
        this.loadedAuthSettings.set(this.toAuthSettingOptions(layers))
        this.authSettingsLoaded.set(true)
      })

    // URL-forging defence: in create-mode, if a non-admin lands on a privileged scope
    // (`platform` or `namespace`, the default or via a hand-crafted URL), bounce the radio
    // to `userOnNs` once the role lookup resolves. We watch `isAdmin` reactively rather
    // than reading it once at mount because the service is async — at mount time the signal
    // is still at its `false` initial value and we cannot tell admin from not-yet-resolved.
    // In platform mode this effect is a no-op (isAdmin is always true).
    effect(() => {
      const admin = this.isAdmin()
      if (admin || this.isEditMode()) return
      const privilegedScopes: IntegrationScope[] = ['platform', 'namespace']
      if (privilegedScopes.includes(this.scopeControl.value)) {
        this.scopeControl.setValue('userOnNs')
      }
    })
  }

  ngOnInit(): void {
    if (this.namespaceId) {
      this.state.setNamespace(this.namespaceId)
    }
    const params = this.route.snapshot.paramMap
    const queryParams = this.route.snapshot.queryParamMap

    const integrationId = params.get('integrationId')

    if (integrationId) {
      this.isEditMode.set(true)
      // Edit-mode: scope is immutable — disable the radio so the user cannot change it.
      this.scopeControl.disable()
      this.loadConfig(integrationId)
      return
    }

    // In platform mode, scope is always 'platform' and the radio is locked.
    if (this.isPlatformMode) {
      this.scopeControl.setValue('platform')
      this.scopeControl.disable()
      this.loadAuthSettingsForScope('platform')
      return
    }

    const hintedScope = this.parseScope(queryParams.get('scope'))
    this.scopeControl.setValue(hintedScope)
    this.loadAuthSettingsForScope(hintedScope)
    // Reload auth settings when the user switches scope in create mode.
    this.scopeControl.valueChanges.pipe(takeUntilDestroyed(this.destroyRef)).subscribe((scope) => {
      this.loadAuthSettingsForScope(scope)
    })
    const templateId = queryParams.get('template')
    if (templateId) {
      this.hydrateFromTemplate(templateId)
    }
  }

  private parseScope(raw: string | null): IntegrationScope {
    return raw && VALID_SCOPES.has(raw as IntegrationScope) ? (raw as IntegrationScope) : 'namespace'
  }

  /**
   * In edit-mode, the scope is **derived from the loaded resource**, not from the URL —
   * a forged `?scope=` would otherwise route the update to the wrong controller. The
   * unified controller returns the entity regardless of scope ; we read `(userId,
   * namespaceId)` to determine which radio option to select.
   *
   * Decision table:
   *   - no userId, no namespaceId → platform
   *   - no userId, namespaceId    → namespace
   *   - userId, namespaceId       → userOnNs
   *   - userId, no namespaceId    → userGlobal
   */
  private deriveScopeFromConfig(config: IntegrationConfig): IntegrationScope {
    if (!config.userId && !config.namespaceId) return 'platform'
    if (!config.userId) return 'namespace'
    return config.namespaceId ? 'userOnNs' : 'userGlobal'
  }

  private loadConfig(id: string): void {
    this.isLoading.set(true)
    // The unified `GET /api/integration-configs/{id}` returns the row regardless of scope
    // (Decision 19 ownership branch). The actual scope is derived from the loaded resource
    // so the radio reflects truth, not the URL hint.
    this.state
      .getById(id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (config) => {
          this.existingConfig = config
          const derivedScope = this.deriveScopeFromConfig(config)
          this.scopeControl.setValue(derivedScope)
          this.applyConfigToForm(config)
          this.loadAuthSettingsForScope(derivedScope)
          this.isLoading.set(false)
        },
        error: () => {
          this.isLoading.set(false)
          console.warn(`[IntegrationForm] Could not load config '${id}' — navigating back`)
          this.navigateBack()
        },
      })
  }

  private hydrateFromTemplate(templateId: string): void {
    this.isLoading.set(true)
    this.state
      .getById(templateId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (config) => {
          this.applyConfigToForm(config)
          this.isLoading.set(false)
          // Strip the template param from the URL so a refresh doesn't re-hydrate over user edits.
          this.router.navigate([], {
            relativeTo: this.route,
            queryParams: { template: null, templateScope: null },
            queryParamsHandling: 'merge',
            replaceUrl: true,
          })
        },
        error: (err) => {
          // Template inaccessible (deleted, 403, network) — drop the loading flag, drop the
          // template param, and stay on a blank create form so the user can still proceed.
          console.warn(`[IntegrationForm] Could not hydrate from template ${templateId}:`, err)
          this.isLoading.set(false)
          this.router.navigate([], {
            relativeTo: this.route,
            queryParams: { template: null, templateScope: null },
            queryParamsHandling: 'merge',
            replaceUrl: true,
          })
        },
      })
  }

  private applyConfigToForm(config: IntegrationConfig): void {
    this.grandfatheredName = config.name
    this.nameControl.setValue(config.name)
    this.descriptionControl.setValue(config.description ?? null)
    this.typeControl.setValue(config.integrationType)
    this.initialParams.set(config.parameters as Record<string, unknown> | null)
    this.paramsValue.set(config.parameters as Record<string, unknown> | null)
    this.environmentControl.setValue(config.environmentName ?? null)
    this.authSettingNameControl.setValue(config.authSettingName ?? null)
    this.savedAuthSettingName.set(config.authSettingName ?? null)
    this.autoGrantControl.setValue(config.autoGrant ?? false)
  }

  private loadAuthSettingsForScope(scope: IntegrationScope): void {
    this.authSettingsLoaded.set(false)
    this.authSettingsScope$.next(scope)
  }

  /**
   * Loads, in parallel, every layer whose auth settings can resolve for an integration of `scope`.
   *
   * `authSettingName` is resolved BY NAME at run time through the overlay layers (platform <
   * user-global < namespace-shared < user x namespace, the most specific winning), so a name
   * defined at a different layer than the integration still resolves — e.g. a shared integration
   * relying on each user's own auth setting. Layers are listed from most to least specific;
   * one failing layer yields no names but never blanks the others.
   */
  private loadAuthSettingLayers(scope: IntegrationScope): Observable<{ label: string; settings: AuthSettingDto[] }[]> {
    const safe = (label: string, settings$: Observable<AuthSettingDto[]>) =>
      settings$.pipe(
        catchError(() => of([] as AuthSettingDto[])),
        map((settings) => ({ label, settings }))
      )
    const platform = safe('platform', this.authSettingState.loadPlatformSettings())
    const userGlobal = safe('mine', this.authSettingState.loadUserSettings('global'))
    if (scope === 'platform' || scope === 'userGlobal') {
      return forkJoin([userGlobal, platform])
    }
    return forkJoin([
      safe('mine', this.authSettingState.loadUserSettings(this.namespaceId!)),
      safe('namespace', this.authSettingState.loadNamespaceSettings(this.namespaceId!)),
      userGlobal,
      platform,
    ])
  }

  /** One option per name (sorted), labelled with the distinct layers defining it. */
  private toAuthSettingOptions(layers: { label: string; settings: AuthSettingDto[] }[]): AuthSettingOption[] {
    const labelsByName = new Map<string, Set<string>>()
    for (const { label, settings } of layers) {
      for (const { name } of settings) {
        if (!name) continue
        labelsByName.set(name, (labelsByName.get(name) ?? new Set<string>()).add(label))
      }
    }
    return [...labelsByName.entries()]
      .sort(([a], [b]) => a.localeCompare(b))
      .map(([name, labels]) => ({ value: name, label: `${name} (${[...labels].join(', ')})` }))
  }

  protected onParamsChange(value: Record<string, unknown> | null): void {
    this.paramsValue.set(value)
  }

  protected submit(): void {
    if (this.nameControl.invalid || this.typeControl.invalid || this.isSubmitting()) return

    // Edit-mode without a loaded existingConfig.id is a corrupt state (load failed, or
    // the id was stripped). Bailing out is safer than firing a PUT on an empty path.
    if (this.isEditMode() && !this.existingConfig?.id) {
      this.navigateBack()
      return
    }

    this.isSubmitting.set(true)
    const trimmedDescription = this.descriptionControl.value?.trim()

    const parameters = this.paramsValue() ? { ...this.paramsValue() } : null
    if (parameters && this.usesEnvironment() && this.requiredCapability() === 'HTTP') {
      delete parameters['baseUrl']
      parameters['allowMutations'] = false
    }
    const draft = {
      name: this.nameControl.value.trim(),
      // Send null (not undefined) when the user cleared the field so the backend clears it.
      description: trimmedDescription ? trimmedDescription : null,
      integrationType: this.typeControl.value,
      parameters,
      environmentName: this.canBindEnvironment() ? this.environmentControl.value : null,
      authSettingName:
        this.usesEnvironment() || this.typeControl.value === 'ENVIRONMENT'
          ? null
          : this.authSettingNameControl.value || null,
      // Never send true for a type the server would reject: the checkbox is hidden for ineligible
      // types, but the control keeps its last value if the user switches type after ticking it.
      autoGrant: this.isAutoGrantable() && this.autoGrantControl.value,
    }
    // getRawValue() includes the scope control even when disabled in edit mode.
    const scope = this.form.getRawValue().scope

    const call$ =
      this.isEditMode() && this.existingConfig?.id
        ? this.state.update(this.existingConfig.id, draft, scope, this.existingConfig)
        : this.state.create(draft, scope, this.namespaceId ?? null)

    call$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: () => this.navigateBack(),
      error: () => this.isSubmitting.set(false),
    })
  }

  protected exportYaml(): void {
    const id = this.existingConfig?.id
    if (!id || this.isExporting()) return

    this.isExporting.set(true)
    this.state
      .exportAsYaml(id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (yaml) => {
          const blob = new Blob([yaml], { type: 'application/yaml' })
          const url = URL.createObjectURL(blob)
          const anchor = document.createElement('a')
          anchor.href = url
          anchor.download = `${this.existingConfig?.name ?? 'integration'}.yaml`
          anchor.click()
          URL.revokeObjectURL(url)
          this.isExporting.set(false)
        },
        error: () => this.isExporting.set(false),
      })
  }

  protected cancel(): void {
    this.navigateBack()
  }

  private navigateBack(): void {
    if (this.isPlatformMode) {
      this.router.navigate(['/agentos', 'admin', 'integration-configs'])
    } else {
      this.router.navigate(['/agentos', this.namespaceId, 'integrations'])
    }
  }

  protected trackByType(_index: number, descriptor: IntegrationTypeDescriptor): string {
    return descriptor.type
  }

  protected trackByScope(_index: number, opt: { value: IntegrationScope }): string {
    return opt.value
  }
}
