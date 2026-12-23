import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, computed, effect, inject, signal } from '@angular/core'
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop'
import { FormArray, FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms'
import { ActivatedRoute, Router } from '@angular/router'
import { MatIcon } from '@angular/material/icon'
import { AiProvider, AiProviderApiTypeEnum } from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT } from '@whoz-oss/design-system'
import { AiProviderConfigStateService, AiProviderScope } from '../../services/ai-provider-config-state.service'
import { NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { offeredScopes } from '../_shared/offered-scopes'

/** Scopes available for creation/editing — platform is read-only, never selectable in a form. */
const VALID_SCOPES: ReadonlySet<AiProviderScope> = new Set(['namespace', 'userOnNs', 'userGlobal'])

const SCOPE_LABEL: Readonly<Record<AiProviderScope, string>> = Object.freeze({
  platform: 'Configuration de niveau plateforme',
  namespace: 'Configuration du namespace',
  userOnNs: 'Pour moi sur ce namespace',
  userGlobal: 'Pour moi globalement',
})

/**
 * AiProviderFormComponent — full-page create / edit form for an AI provider (story 6.6).
 *
 * Mode is determined by the route param `:aiProviderId`:
 * - `/:namespaceId/ai-providers/new`                  → create mode
 * - `/:namespaceId/ai-providers/:aiProviderId/edit`   → edit mode
 *
 * The active scope is driven by the `?scope=` query param in create mode (radio selector
 * exposed). In edit mode the scope is **derived from the loaded resource** (presence of
 * `userId`/`namespaceId`) — the query param is ignored to prevent forged URLs from routing
 * the update to the wrong controller (lesson learned from story 6.5).
 *
 * apiKey masking (NFR-SEC-1, FR25): on edit, the loaded apiKey is the masked sentinel
 * returned by the backend. If the user does not change it, the state service omits the
 * field from the update payload so the backend keeps the persisted credential. Pattern
 * inherited from PR #811.
 *
 * Cross-link `?template=<id>` (create only) hydrates name/apiType/baseUrl/description from
 * the referenced provider; the `apiKey` is intentionally NOT hydrated — the user must type
 * a new key for an override (we don't carry a credential across resources).
 */
@Component({
  selector: 'agentos-ai-provider-form',
  imports: [DS_PAGE_KIT, MatIcon, ReactiveFormsModule],
  templateUrl: './ai-provider-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AiProviderFormComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly state = inject(AiProviderConfigStateService)
  private readonly namespaceRole = inject(NamespaceRoleStateService)

  /**
   * Namespace scoping this form. `undefined` when loaded from an admin route
   * (`admin/ai-providers/new`, `admin/ai-providers/:id/edit`) — platform context.
   * A concrete UUID when loaded from `/:namespaceId/ai-providers/*`.
   */
  protected readonly namespaceId: string | undefined = this.route.snapshot.params['namespaceId'] as string | undefined

  /**
   * Whether this form is operating in platform-admin context.
   * True when there is no `:namespaceId` param in the route (admin/* routes).
   * In platform mode:
   * - the scope selector is hidden (scope is implicitly 'namespace' = platform-level)
   * - create payload has namespaceId: null (platform scope, namespaceId IS NULL)
   * - navigateBack() returns to /agentos/admin/ai-providers
   */
  protected readonly isPlatformMode = this.namespaceId === undefined

  /**
   * Whether the current user can write at namespace scope (super-admin OR namespace ADMIN
   * by Neo4j relation). Drives the namespace radio option's disabled state — non-admins
   * cannot pick `scope='namespace'` because the backend would 403. Defaults to `false`
   * until the lookup resolves; safe — admins see options enable as soon as the role lands.
   * In platform mode, always true (super-admin access is enforced by the backend).
   */
  protected readonly isAdmin = this.isPlatformMode
    ? signal(true)
    : toSignal(this.namespaceRole.isAdminOfNamespace$(this.namespaceId!), { initialValue: false })

  protected readonly apiTypeOptions = Object.values(AiProviderApiTypeEnum)

  protected readonly scopeOptions: ReadonlyArray<{ value: AiProviderScope; label: string }> = [
    { value: 'namespace', label: SCOPE_LABEL.namespace },
    { value: 'userOnNs', label: SCOPE_LABEL.userOnNs },
    { value: 'userGlobal', label: SCOPE_LABEL.userGlobal },
  ]

  protected readonly form = new FormGroup({
    name: new FormControl<string>('', {
      nonNullable: true,
      validators: [Validators.required, Validators.minLength(1)],
    }),
    description: new FormControl<string | null>(null),
    apiType: new FormControl<AiProviderApiTypeEnum>(AiProviderApiTypeEnum.OpenAI, {
      nonNullable: true,
      validators: [Validators.required],
    }),
    baseUrl: new FormControl<string>('', { nonNullable: true }),
    apiKey: new FormControl<string>('', { nonNullable: true }),
    scope: new FormControl<AiProviderScope>('namespace', { nonNullable: true }),
    headers: new FormArray<FormGroup<{ key: FormControl<string>; value: FormControl<string> }>>([], { validators: [] }),
  })

  protected get nameControl() {
    return this.form.controls.name
  }
  protected get descriptionControl() {
    return this.form.controls.description
  }
  protected get apiTypeControl() {
    return this.form.controls.apiType
  }
  protected get baseUrlControl() {
    return this.form.controls.baseUrl
  }
  protected get apiKeyControl() {
    return this.form.controls.apiKey
  }
  protected get scopeControl() {
    return this.form.controls.scope
  }

  protected get headersArray() {
    return this.form.controls.headers
  }

  protected addHeader(): void {
    this.headersArray.push(
      new FormGroup({
        key: new FormControl<string>('', { nonNullable: true, validators: [Validators.required] }),
        value: new FormControl<string>('', { nonNullable: true }),
      })
    )
  }

  protected removeHeader(index: number): void {
    this.headersArray.removeAt(index)
  }

  protected readonly isEditMode = signal(false)
  protected readonly offeredScopeOptions = computed(() =>
    offeredScopes(this.scopeOptions, {
      isPlatformMode: this.isPlatformMode,
      isEditMode: this.isEditMode(),
      isAdmin: this.isAdmin(),
    })
  )
  protected readonly isSubmitting = signal(false)
  protected readonly isLoading = signal(false)

  /** Kept for the update payload (preserves server-side userId/namespaceId). */
  private existingConfig: AiProvider | null = null

  /**
   * Snapshot of the apiKey value loaded from the server (typically a masked sentinel).
   * On submit we compare the current control value to this snapshot — if unchanged, we
   * tell the state service to omit the apiKey field from the update payload (FR25).
   */
  private initialApiKey = ''

  constructor() {
    // URL-forging defence: in create-mode, if a non-admin lands on `?scope=namespace` (the
    // default, or via a hand-crafted URL), bounce the radio to `userOnNs` once the role
    // lookup resolves. We watch reactively because the role lookup is async.
    // In platform mode, scope is always 'namespace' (platform-level) and never bounced.
    if (!this.isPlatformMode) {
      effect(() => {
        const offered = this.offeredScopeOptions()
        if (this.isEditMode()) return
        if (!offered.some((option) => option.value === this.scopeControl.value)) {
          this.scopeControl.setValue('userOnNs')
        }
      })
    }
  }

  ngOnInit(): void {
    if (this.namespaceId) this.state.setNamespace(this.namespaceId)
    const params = this.route.snapshot.paramMap
    const queryParams = this.route.snapshot.queryParamMap

    const aiProviderId = params.get('aiProviderId')
    const hintedScope = this.isPlatformMode ? 'namespace' : this.parseScope(queryParams.get('scope'))

    if (aiProviderId) {
      this.isEditMode.set(true)
      // Edit-mode: scope is immutable — disable the radio so the user cannot change it.
      this.scopeControl.disable()
      this.apiTypeControl.disable()
      this.loadConfig(aiProviderId)
      return
    }

    this.scopeControl.setValue(hintedScope)
    const templateId = queryParams.get('template')
    if (templateId) {
      this.hydrateFromTemplate(templateId)
    }
  }

  private parseScope(raw: string | null): AiProviderScope {
    return raw && VALID_SCOPES.has(raw as AiProviderScope) ? (raw as AiProviderScope) : 'namespace'
  }

  /**
   * In edit-mode, the scope is **derived from the loaded resource**, not from the URL —
   * a forged `?scope=` would otherwise route the update to the wrong controller.
   */
  private deriveScopeFromConfig(config: AiProvider): AiProviderScope {
    const isUserScope = !!config.userId
    if (!isUserScope) return 'namespace'
    return config.namespaceId ? 'userOnNs' : 'userGlobal'
  }

  private loadConfig(id: string): void {
    this.isLoading.set(true)
    // The unified `GET /api/ai-providers/{id}` returns the row regardless of scope —
    // the evaluator's ownership branch grants access to the caller's overlays without
    // namespace membership. Scope is derived from the loaded resource (presence of
    // userId / namespaceId), never from the URL hint, so a forged `?scope=` cannot
    // misroute the update.
    this.state
      .getById(id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (config) => {
          this.existingConfig = config
          this.scopeControl.setValue(this.deriveScopeFromConfig(config))
          this.applyConfigToForm(config)
          this.isLoading.set(false)
        },
        error: () => {
          this.isLoading.set(false)
          console.warn(`[AiProviderForm] Could not load provider '${id}' — navigating back`)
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
          // Hydrate everything except the apiKey — credentials don't carry across overrides.
          this.nameControl.setValue(config.name)
          this.descriptionControl.setValue(config.description ?? null)
          this.apiTypeControl.setValue(config.apiType as AiProviderApiTypeEnum)
          this.baseUrlControl.setValue(config.baseUrl ?? '')
          this.apiKeyControl.setValue('')
          this.initialApiKey = ''
          this.apiKeyControl.markAsTouched()
          this.isLoading.set(false)
          // Strip the template param so a refresh doesn't re-hydrate over user edits.
          this.router.navigate([], {
            relativeTo: this.route,
            queryParams: { template: null, templateScope: null },
            queryParamsHandling: 'merge',
            replaceUrl: true,
          })
        },
        error: (err) => {
          console.warn(`[AiProviderForm] Could not hydrate from template ${templateId}:`, err)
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

  private applyConfigToForm(config: AiProvider): void {
    this.nameControl.setValue(config.name)
    this.descriptionControl.setValue(config.description ?? null)
    this.apiTypeControl.setValue(config.apiType as AiProviderApiTypeEnum)
    this.baseUrlControl.setValue(config.baseUrl ?? '')
    const loadedApiKey = config.apiKey ?? ''
    this.apiKeyControl.setValue(loadedApiKey)
    this.initialApiKey = loadedApiKey
    // Hydrate headers from the loaded config
    this.headersArray.clear()
    for (const [key, value] of Object.entries(config.headers ?? {})) {
      this.headersArray.push(
        new FormGroup({
          key: new FormControl<string>(key, { nonNullable: true, validators: [Validators.required] }),
          value: new FormControl<string>(value, { nonNullable: true }),
        })
      )
    }
  }

  protected submit(): void {
    if (this.form.invalid || this.isSubmitting()) return
    if (
      !this.isPlatformMode &&
      !this.isEditMode() &&
      !this.offeredScopeOptions().some((o) => o.value === this.scopeControl.value)
    )
      return

    if (this.isEditMode() && !this.existingConfig?.id) {
      this.navigateBack()
      return
    }

    this.isSubmitting.set(true)
    const trimmedDescription = this.descriptionControl.value?.trim()
    const baseUrl = this.baseUrlControl.value.trim()
    const currentApiKey = this.apiKeyControl.value
    // apiKey masking: in edit mode, if the user did not modify the field, send null so the
    // state service omits the key from the update payload. In create mode, an empty string
    // means "no key" (sent as null too — backend accepts no apiKey on create).
    const apiKey = this.isEditMode() && currentApiKey === this.initialApiKey ? null : currentApiKey

    const headerEntries = this.headersArray.controls
      .filter((g) => g.controls.key.value.trim())
      .map((g) => [g.controls.key.value.trim(), g.controls.value.value] as [string, string])
    const headers = headerEntries.length > 0 ? Object.fromEntries(headerEntries) : null

    const draft = {
      name: this.nameControl.value.trim(),
      apiType: this.apiTypeControl.value,
      description: trimmedDescription ? trimmedDescription : null,
      baseUrl: baseUrl ? baseUrl : null,
      apiKey,
      headers,
    }
    const scope = this.form.getRawValue().scope

    // In platform mode, namespaceId is null (platform scope: namespaceId IS NULL).
    // The state service assembles the payload with namespaceId: null for the backend.
    const namespaceIdForCreate = this.isPlatformMode ? null : (this.namespaceId ?? null)

    const call$ =
      this.isEditMode() && this.existingConfig?.id
        ? this.state.update(this.existingConfig.id, draft, scope, this.existingConfig)
        : this.state.create(draft, scope, namespaceIdForCreate)

    call$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: () => this.navigateBack(),
      error: () => this.isSubmitting.set(false),
    })
  }

  protected cancel(): void {
    this.navigateBack()
  }

  private navigateBack(): void {
    if (this.isPlatformMode) {
      this.router.navigate(['/agentos', 'admin', 'ai-providers'])
    } else {
      this.router.navigate(['/agentos', this.namespaceId!, 'ai-providers'])
    }
  }

  protected trackByScope(_index: number, opt: { value: AiProviderScope }): string {
    return opt.value
  }
}
