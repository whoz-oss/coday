import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  OnInit,
  Signal,
  computed,
  effect,
  inject,
  signal,
} from '@angular/core'
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop'
import { catchError, of } from 'rxjs'
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms'
import { ActivatedRoute, Router } from '@angular/router'
import {
  AiProvider,
  AiProviderApiTypeEnum,
  AiProviderControllerService,
  AiModel,
  AiModelControllerService,
  ModelApi,
  ModelPricing,
  ReasoningEffort,
} from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT } from '@whoz-oss/design-system'
import { MODEL_API_LABELS } from '../../services/chat-model.utils'
import { SCREAMING_CASE_NAME_HINT, screamingCaseNameValidator } from '../_shared/naming.validators'

/**
 * AiModelFormComponent — full-page create / edit form for an AI model.
 *
 * Mode is determined by the presence of `:modelId` in the route params:
 * - `/:namespaceId/ai-models/new`               → create mode
 * - `/:namespaceId/ai-models/:modelId/edit`      → edit mode
 *
 * The namespaceId is fixed at creation time and never shown as an editable field.
 * The aiProviderId (provider) is chosen from a select in create mode and becomes
 * read-only in edit mode — it cannot be reassigned after creation.
 *
 * On success or cancel, navigates back to /:namespaceId/ai-models.
 */
/** API types where the backend rejects a reasoning effort (mirrors `AiApiType.supportsReasoningEffort`). */
const NO_REASONING_EFFORT_API_TYPES: readonly AiProviderApiTypeEnum[] = [
  AiProviderApiTypeEnum.Anthropic,
  AiProviderApiTypeEnum.Gemini,
]

@Component({
  selector: 'agentos-ai-model-form',
  imports: [DS_PAGE_KIT, ReactiveFormsModule],
  templateUrl: './ai-model-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AiModelFormComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly aiModelController = inject(AiModelControllerService)
  private readonly aiProviderController = inject(AiProviderControllerService)

  /**
   * Namespace scoping this form. `undefined` when loaded from an admin route
   * (`admin/ai-models/new`, `admin/ai-models/:id/edit`) — platform context.
   * A concrete UUID when loaded from `/:namespaceId/ai-models/*`.
   */
  protected readonly namespaceId: string | undefined = this.route.snapshot.params['namespaceId'] as string | undefined

  /**
   * Whether this form is operating in platform-admin context.
   * True when there is no `:namespaceId` param in the route (admin/* routes).
   * In platform mode:
   * - providers are loaded from the platform scope (namespaceId IS NULL)
   * - create payload has namespaceId: undefined (omitted → backend infers platform scope)
   * - navigateBack() returns to /agentos/admin/ai-models
   */
  protected readonly isPlatformMode = this.namespaceId === undefined

  /**
   * All providers for the current scope — used to populate the provider select.
   * In platform mode, loads platform-level providers (listAiProvider with namespaceId='none'
   * sentinel — the only place where the sentinel is used, at the API boundary).
   * In namespace mode, loads namespace-scoped providers.
   */
  protected readonly providers = toSignal(
    this.aiProviderController
      .listAiProvider(this.isPlatformMode ? 'none' : this.namespaceId)
      .pipe(catchError(() => of([] as AiProvider[]))),
    { initialValue: [] as AiProvider[] }
  )

  /**
   * Alias of the edited model as stored. It stays valid even when it is not SCREAMING_UPPER_CASE, so a legacy
   * model can be edited without a rename that would break the agents naming it.
   */
  private grandfatheredAlias: string | null = null

  protected readonly aliasHint = `Optional. ${SCREAMING_CASE_NAME_HINT}`

  protected readonly form = new FormGroup({
    aiProviderId: new FormControl<string>('', {
      nonNullable: true,
      validators: [Validators.required],
    }),
    apiModelName: new FormControl<string>('', {
      nonNullable: true,
      validators: [Validators.required, Validators.minLength(1)],
    }),
    description: new FormControl<string | null>(null),
    alias: new FormControl<string>('', {
      nonNullable: true,
      validators: [screamingCaseNameValidator(() => this.grandfatheredAlias)],
    }),
    priority: new FormControl<number>(0, { nonNullable: true }),
    temperature: new FormControl<number | null>(null),
    contextWindow: new FormControl<number | null>(null),
    maxCompletionTokens: new FormControl<number | null>(null),
    api: new FormControl<ModelApi | null>(null),
    reasoningEffort: new FormControl<ReasoningEffort | null>(null),
    supportsAdvancedExecution: new FormControl<boolean>(false, { nonNullable: true }),
    pricing: new FormGroup({
      inputMTokens: new FormControl<number | null>(null),
      outputMTokens: new FormControl<number | null>(null),
      cacheWrite: new FormControl<number | null>(null),
      cacheRead: new FormControl<number | null>(null),
    }),
  })

  protected get aiProviderIdControl() {
    return this.form.controls.aiProviderId
  }

  protected get apiModelNameControl() {
    return this.form.controls.apiModelName
  }

  protected get descriptionControl() {
    return this.form.controls.description
  }

  protected get aliasControl() {
    return this.form.controls.alias
  }

  protected get priorityControl() {
    return this.form.controls.priority
  }

  protected get temperatureControl() {
    return this.form.controls.temperature
  }

  protected get contextWindowControl() {
    return this.form.controls.contextWindow
  }

  protected get maxCompletionTokensControl() {
    return this.form.controls.maxCompletionTokens
  }

  protected get apiControl() {
    return this.form.controls.api
  }

  protected get reasoningEffortControl() {
    return this.form.controls.reasoningEffort
  }

  protected get supportsAdvancedExecutionControl() {
    return this.form.controls.supportsAdvancedExecution
  }

  protected get pricingGroup() {
    return this.form.controls.pricing
  }

  /** APIs offered in the select; the empty option (null) is Auto, where the server picks one. */
  protected readonly apiOptions = Object.values(ModelApi).map((value) => ({ value, label: MODEL_API_LABELS[value] }))

  /** Effort levels offered in the select; the empty option (null) keeps the provider default. */
  protected readonly reasoningEffortOptions = Object.values(ReasoningEffort)

  private readonly selectedProviderId = toSignal(this.form.controls.aiProviderId.valueChanges, {
    initialValue: this.form.controls.aiProviderId.value,
  })

  /** API type of the selected provider; undefined while none is selected or loaded. */
  private readonly selectedApiType = computed(
    () => this.providers().find((p) => p.id === this.selectedProviderId())?.apiType
  )

  /** True when the selected provider has a single API (the backend rejects a choice): the select is cleared and disabled. */
  protected readonly apiUnsupported = computed(() => {
    const apiType = this.selectedApiType()
    return apiType !== undefined && apiType !== AiProviderApiTypeEnum.OpenAI
  })

  /**
   * True when the selected provider cannot take a reasoning effort yet (the backend rule is
   * `AiApiType.supportsReasoningEffort`): the select is cleared and disabled.
   */
  protected readonly reasoningEffortUnsupported = computed(() => {
    const apiType = this.selectedApiType()
    return apiType !== undefined && NO_REASONING_EFFORT_API_TYPES.includes(apiType)
  })

  protected readonly apiValue = toSignal(this.form.controls.api.valueChanges, {
    initialValue: this.form.controls.api.value,
  })

  private readonly temperatureValue = toSignal(this.form.controls.temperature.valueChanges, {
    initialValue: this.form.controls.temperature.value,
  })

  private readonly reasoningEffortValue = toSignal(this.form.controls.reasoningEffort.valueChanges, {
    initialValue: this.form.controls.reasoningEffort.value,
  })

  /** OpenAI reasoning models (GPT-5.1 and later) refuse a temperature other than 1 together with an effort. */
  protected readonly temperatureMayConflictWithEffort = computed(() => {
    const temperature = this.temperatureValue()
    return this.reasoningEffortValue() != null && temperature != null && temperature !== 1
  })

  protected readonly isEditMode = signal(false)
  protected readonly isSubmitting = signal(false)
  protected readonly isLoading = signal(false)

  /**
   * Display label for the locked provider field in edit mode.
   * Derived reactively from providers + aiProviderId so it resolves correctly
   * regardless of which signal settles first (providers load vs model load).
   */
  protected readonly selectedProviderLabel = computed(() => {
    const id = this.aiProviderIdControl.value
    const provider = this.providers().find((p) => p.id === id)
    return provider ? `${provider.name} (${provider.apiType})` : id
  })

  /** Kept for the update payload (preserves server-side fields). */
  private existingModel: AiModel | null = null

  constructor() {
    this.clearAndDisableWhile(this.apiUnsupported, this.apiControl)
    this.clearAndDisableWhile(this.reasoningEffortUnsupported, this.reasoningEffortControl)
  }

  private clearAndDisableWhile(unsupported: Signal<boolean>, control: FormControl): void {
    effect(() => {
      if (unsupported()) {
        control.setValue(null)
        control.disable()
      } else {
        control.enable()
      }
    })
  }

  ngOnInit(): void {
    const modelId = this.route.snapshot.paramMap.get('modelId')
    if (modelId) {
      this.isEditMode.set(true)
      this.loadModel(modelId)
    }
  }

  private loadModel(id: string): void {
    this.isLoading.set(true)
    this.aiModelController
      .getByIdAiModel(id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (model) => {
          this.existingModel = model
          this.aiProviderIdControl.setValue(model.aiProviderId)
          // Provider cannot be changed after creation — lock the control
          this.aiProviderIdControl.disable()
          this.apiModelNameControl.setValue(model.apiModelName)
          this.descriptionControl.setValue(model.description ?? null)
          this.grandfatheredAlias = model.alias ?? null
          this.aliasControl.setValue(model.alias ?? '')
          this.priorityControl.setValue(model.priority ?? 0)
          this.temperatureControl.setValue(model.temperature ?? null)
          this.contextWindowControl.setValue(model.contextWindow ?? null)
          this.maxCompletionTokensControl.setValue(model.maxCompletionTokens ?? null)
          this.apiControl.setValue(model.api ?? null)
          this.reasoningEffortControl.setValue(model.reasoningEffort ?? null)
          this.supportsAdvancedExecutionControl.setValue(model.supportsAdvancedExecution ?? false)
          this.pricingGroup.setValue({
            inputMTokens: model.pricing?.inputMTokens ?? null,
            outputMTokens: model.pricing?.outputMTokens ?? null,
            cacheWrite: model.pricing?.cacheWrite ?? null,
            cacheRead: model.pricing?.cacheRead ?? null,
          })
          this.isLoading.set(false)
        },
        error: () => {
          this.isLoading.set(false)
          this.navigateBack()
        },
      })
  }

  protected submit(): void {
    if (this.form.invalid || this.isSubmitting()) return

    this.isSubmitting.set(true)

    // getRawValue() includes disabled controls (aiProviderId in edit mode)
    const raw = this.form.getRawValue()

    const rawPricing = raw.pricing
    const hasPricing =
      rawPricing.inputMTokens != null ||
      rawPricing.outputMTokens != null ||
      rawPricing.cacheWrite != null ||
      rawPricing.cacheRead != null
    const pricing: ModelPricing | undefined = hasPricing
      ? {
          isEmpty: false,
          inputMTokens: rawPricing.inputMTokens ?? undefined,
          outputMTokens: rawPricing.outputMTokens ?? undefined,
          cacheWrite: rawPricing.cacheWrite ?? undefined,
          cacheRead: rawPricing.cacheRead ?? undefined,
        }
      : undefined

    const payload: AiModel = {
      ...(this.existingModel ?? {}),
      aiProviderId: raw.aiProviderId,
      // In platform mode, namespaceId is omitted (undefined) so the backend infers
      // platform scope (namespaceId IS NULL). In namespace mode, the existing model's
      // namespaceId is preserved via the spread above.
      namespaceId: this.isPlatformMode ? undefined : (this.existingModel?.namespaceId ?? this.namespaceId),
      apiModelName: raw.apiModelName.trim(),
      description: raw.description?.trim() || undefined,
      alias: raw.alias.trim() || undefined,
      priority: raw.priority,
      temperature: raw.temperature ?? undefined,
      contextWindow: raw.contextWindow ?? undefined,
      maxCompletionTokens: raw.maxCompletionTokens ?? undefined,
      // Omitted when Auto: the backend then clears the stored one.
      api: raw.api ?? undefined,
      reasoningEffort: raw.reasoningEffort ?? undefined,
      supportsAdvancedExecution: raw.supportsAdvancedExecution,
      pricing,
    }

    const call$ = this.isEditMode()
      ? this.aiModelController.updateAiModel(this.existingModel!.id ?? '', payload)
      : this.aiModelController.createAiModel(payload)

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
      this.router.navigate(['/agentos', 'admin', 'ai-models'])
    } else {
      this.router.navigate(['/agentos', this.namespaceId!, 'ai-models'])
    }
  }

  protected trackByProvider(_index: number, provider: AiProvider): string {
    return provider.id ?? ''
  }
}
