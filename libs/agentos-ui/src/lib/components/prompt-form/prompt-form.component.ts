import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, inject, signal } from '@angular/core'
import { HttpErrorResponse } from '@angular/common/http'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import {
  AbstractControl,
  FormArray,
  FormControl,
  FormGroup,
  ReactiveFormsModule,
  ValidationErrors,
  Validators,
} from '@angular/forms'
import { ActivatedRoute, Router } from '@angular/router'
import { MatIcon } from '@angular/material/icon'
import {
  AgentConfig,
  AgentConfigControllerService,
  ConfigFileKindEnum,
  Prompt,
  PromptParameter,
} from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT } from '@whoz-oss/design-system'
import { catchError, of } from 'rxjs'
import { PromptStateService } from '../../services/prompt-state.service'
import { injectConfigFile } from '../../services/config-files.service'
import { ConfigFilePanelComponent } from '../config-file-status/config-file-panel.component'
import { ConfigFileTagComponent } from '../config-file-status/config-file-tag.component'

/**
 * PromptFormComponent — full-page create / edit form for a prompt.
 *
 * Mode is determined by the presence of `:promptId` in the route params:
 * - `/:namespaceId/prompts/new`              → create mode (namespace scope)
 * - `/:namespaceId/prompts/:promptId/edit`   → edit mode (namespace scope)
 * - `/admin/prompts/new`                     → create mode (platform scope, no namespaceId)
 * - `/admin/prompts/:promptId/edit`          → edit mode (platform scope)
 *
 * Platform mode is detected when `namespaceId` is absent from the route params.
 * In platform mode, `namespaceId` is omitted from the payload (platform scope).
 * On success or cancel, navigates back to the appropriate list route.
 *
 * ## Content section
 *
 * The `content` field is an ordered list of free-text strings. The user can add
 * and remove entries (minimum 1 must remain). Each entry is a multiline textarea
 * supporting @AgentName references and {{paramName}} interpolations.
 * Blank entries are rejected by the backend — inline validation surfaces this before submit.
 *
 * ## Parameters section
 *
 * The `parameters` field is a dynamic list of named placeholders. Each parameter
 * has a required name, an optional description, and a required defaultValue.
 *
 * ## Agent Config (namespace scope only, immutable post-creation)
 *
 * In namespace mode, the form offers an optional select to link the prompt to an
 * AgentConfig from the same namespace. This field is immutable after creation:
 * in edit mode it is shown as read-only text when already set, and hidden otherwise.
 */
@Component({
  selector: 'agentos-prompt-form',
  imports: [ConfigFilePanelComponent, ConfigFileTagComponent, MatIcon, ReactiveFormsModule, DS_PAGE_KIT],
  templateUrl: './prompt-form.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PromptFormComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly promptState = inject(PromptStateService)
  private readonly agentConfigController = inject(AgentConfigControllerService)

  protected readonly namespaceId: string | undefined = this.route.snapshot.params['namespaceId'] as string | undefined
  /** Where the edited config comes from: its file, a database copy that masks its file, or neither. */
  protected readonly configFile = injectConfigFile(
    this.namespaceId,
    ConfigFileKindEnum.PROMPT,
    this.route.snapshot.paramMap.get('promptId') ?? undefined
  )
  /** True when loaded from /admin/prompts — platform scope, no namespaceId in route. */
  protected readonly isPlatformMode = !this.namespaceId

  // ---------------------------------------------------------------------------
  // Form structure
  // ---------------------------------------------------------------------------

  protected readonly form = new FormGroup({
    name: new FormControl<string>('', {
      nonNullable: true,
      validators: [Validators.required, Validators.minLength(1)],
    }),
    description: new FormControl<string | null>(null),
    agentConfigId: new FormControl<string | null>(null),
    externalMetadataJson: new FormControl<string>('', {
      nonNullable: true,
      validators: [jsonValidator],
    }),
    content: new FormArray<FormControl<string>>([this.createContentControl()], { validators: [Validators.required] }),
    parameters: new FormArray<FormGroup<ParameterGroup>>([]),
  })

  protected get nameControl() {
    return this.form.controls.name
  }

  protected get descriptionControl() {
    return this.form.controls.description
  }

  protected get agentConfigIdControl() {
    return this.form.controls.agentConfigId
  }

  protected get externalMetadataJsonControl() {
    return this.form.controls.externalMetadataJson
  }

  protected get contentArray() {
    return this.form.controls.content
  }

  protected get parametersArray() {
    return this.form.controls.parameters
  }

  // ---------------------------------------------------------------------------
  // UI state signals
  // ---------------------------------------------------------------------------

  protected readonly isEditMode = signal(false)
  protected readonly isSubmitting = signal(false)
  protected readonly isLoading = signal(false)
  protected readonly isExporting = signal(false)
  protected readonly errorMessage = signal<string | null>(null)

  /** Displayed literally in the hint text — avoids Angular interpolation parsing issues. */
  protected readonly paramPlaceholderSyntax = '{{paramName}}'

  /** AgentConfigs available in the current namespace (empty in platform mode). */
  private readonly agentConfigs = signal<AgentConfig[]>([])

  /** Public signal for the template — list of available AgentConfigs. */
  protected readonly availableAgentConfigs = this.agentConfigs.asReadonly()

  /** Kept for the update payload (preserves server-side fields like id). */
  private existingPrompt: Prompt | null = null

  // ---------------------------------------------------------------------------
  // Lifecycle
  // ---------------------------------------------------------------------------

  ngOnInit(): void {
    const promptId = this.route.snapshot.paramMap.get('promptId')
    if (promptId) {
      this.isEditMode.set(true)
      this.loadPrompt(promptId)
    }
    // Load available AgentConfigs — platform agents in platform mode, namespace agents otherwise.
    if (this.isPlatformMode) {
      this.loadPlatformAgentConfigs()
    } else if (this.namespaceId) {
      this.loadAgentConfigs(this.namespaceId)
    }
  }

  private loadPrompt(id: string): void {
    this.isLoading.set(true)
    this.promptState
      .getById(id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (prompt) => {
          this.existingPrompt = prompt
          this.hydrateForm(prompt)
          this.isLoading.set(false)
        },
        error: () => {
          this.isLoading.set(false)
          this.navigateBack()
        },
      })
  }

  /**
   * Load AgentConfigs available in the namespace for the optional agentConfigId select.
   * Uses listByParentAgentConfig which returns namespace-scoped configs.
   * Errors are silently ignored — the select simply stays hidden.
   */
  private loadAgentConfigs(namespaceId: string): void {
    this.agentConfigController
      .listByParentAgentConfig(namespaceId)
      .pipe(
        takeUntilDestroyed(this.destroyRef),
        catchError(() => of([] as AgentConfig[]))
      )
      .subscribe((configs) => this.agentConfigs.set(configs))
  }

  /**
   * Load platform-level AgentConfigs for the optional agentConfigId select in platform mode.
   * Errors are silently ignored — the select simply stays hidden.
   */
  private loadPlatformAgentConfigs(): void {
    this.agentConfigController
      .listPlatformAgentsAgentConfig()
      .pipe(
        takeUntilDestroyed(this.destroyRef),
        catchError(() => of([] as AgentConfig[]))
      )
      .subscribe((configs) => this.agentConfigs.set(configs))
  }

  /** Populate the reactive form from an existing Prompt. */
  private hydrateForm(prompt: Prompt): void {
    this.nameControl.setValue(prompt.name)
    this.descriptionControl.setValue(prompt.description ?? null)
    this.agentConfigIdControl.setValue(prompt.agentConfigId ?? null)

    // Rebuild content FormArray
    this.contentArray.clear()
    const contentEntries = prompt.content.length > 0 ? prompt.content : ['']
    contentEntries.forEach((entry) => this.contentArray.push(this.createContentControl(entry)))

    // Rebuild parameters FormArray
    this.parametersArray.clear()
    ;(prompt.parameters ?? []).forEach((param) => this.parametersArray.push(this.createParameterGroup(param)))

    // Hydrate external metadata as pretty-printed JSON string
    this.externalMetadataJsonControl.setValue(
      prompt.externalMetadata ? JSON.stringify(prompt.externalMetadata, null, 2) : ''
    )
  }

  // ---------------------------------------------------------------------------
  // AgentConfig helpers
  // ---------------------------------------------------------------------------

  /**
   * Resolve an AgentConfig name by id for display in read-only edit mode.
   * Falls back to the raw id if the config is not in the loaded list.
   */
  protected resolveAgentConfigName(agentConfigId: string): string {
    return this.agentConfigs().find((c) => c.id === agentConfigId)?.name ?? agentConfigId
  }

  // ---------------------------------------------------------------------------
  // Content array helpers
  // ---------------------------------------------------------------------------

  private createContentControl(value = ''): FormControl<string> {
    return new FormControl<string>(value, {
      nonNullable: true,
      // Validators.required rejects empty strings; pattern rejects whitespace-only.
      validators: [Validators.required, Validators.pattern(/\S/)],
    })
  }

  protected addContentEntry(): void {
    this.contentArray.push(this.createContentControl())
  }

  protected removeContentEntry(index: number): void {
    if (this.contentArray.length > 1) {
      this.contentArray.removeAt(index)
    }
  }

  // ---------------------------------------------------------------------------
  // Parameters array helpers
  // ---------------------------------------------------------------------------

  private createParameterGroup(param?: Partial<PromptParameter>): FormGroup<ParameterGroup> {
    return new FormGroup<ParameterGroup>({
      name: new FormControl<string>(param?.name ?? '', {
        nonNullable: true,
        validators: [Validators.required, Validators.minLength(1)],
      }),
      description: new FormControl<string | null>(param?.description ?? null),
      defaultValue: new FormControl<string>(param?.defaultValue ?? '', {
        nonNullable: true,
        validators: [Validators.required],
      }),
    })
  }

  protected addParameter(): void {
    this.parametersArray.push(this.createParameterGroup())
  }

  protected removeParameter(index: number): void {
    this.parametersArray.removeAt(index)
  }

  // ---------------------------------------------------------------------------
  // Submit / Cancel
  // ---------------------------------------------------------------------------

  protected submit(): void {
    if (this.form.invalid || this.isSubmitting()) return

    this.isSubmitting.set(true)

    const isEdit = this.isEditMode() && !!this.existingPrompt?.id

    const payload: Prompt = {
      ...(this.existingPrompt ?? {}),
      namespaceId: this.namespaceId,
      sourceLanguage: this.existingPrompt?.sourceLanguage ?? 'en',
      name: this.nameControl.value.trim(),
      description: this.descriptionControl.value?.trim() || undefined,
      // No client-side blank filter: Validators.pattern(/\S/) already prevents submit
      // when any entry is whitespace-only. The raw trimmed value is sent as-is so the
      // backend sees exactly what the user typed.
      content: this.contentArray.controls.map((ctrl) => ctrl.value.trim()),
      parameters: this.parametersArray.controls.map((group) => ({
        name: group.controls.name.value.trim(),
        description: group.controls.description.value?.trim() || undefined,
        defaultValue: group.controls.defaultValue.value.trim(),
      })),
    }

    if (!isEdit) {
      // agentConfigId is immutable post-creation — only include it in the create payload.
      payload.agentConfigId = this.agentConfigIdControl.value || null
    }

    // externalMetadata: parse JSON string, or null if empty.
    const rawJson = this.externalMetadataJsonControl.value.trim()
    payload.externalMetadata = rawJson ? JSON.parse(rawJson) : null

    const call$ = isEdit ? this.promptState.update(this.existingPrompt!.id!, payload) : this.promptState.create(payload)

    this.errorMessage.set(null)

    call$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: () => this.navigateBack(),
      error: (err: HttpErrorResponse) => {
        this.isSubmitting.set(false)
        if (err.status === 409) {
          this.errorMessage.set(`A prompt named "${payload.name}" already exists in this scope.`)
        } else if (err.status === 400) {
          this.errorMessage.set(err.error?.message ?? 'Invalid prompt data.')
        } else {
          this.errorMessage.set('An unexpected error occurred. Please try again.')
        }
      },
    })
  }

  protected exportYaml(): void {
    const id = this.existingPrompt?.id
    if (!id || this.isExporting()) return

    this.isExporting.set(true)
    this.promptState
      .exportAsYaml(id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (yaml) => {
          const blob = new Blob([yaml], { type: 'application/yaml' })
          const url = URL.createObjectURL(blob)
          const anchor = document.createElement('a')
          anchor.href = url
          anchor.download = `${this.existingPrompt?.name ?? 'prompt'}.yaml`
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
      this.router.navigate(['/agentos', 'admin', 'prompts'])
    } else {
      this.router.navigate(['/agentos', this.namespaceId, 'prompts'])
    }
  }
}

/**
 * Validates that the control value is either empty (allowed) or valid JSON.
 * An empty / whitespace-only value is treated as "no metadata" and passes validation.
 */
function jsonValidator(control: AbstractControl): ValidationErrors | null {
  const value = (control.value as string)?.trim()
  if (!value) return null
  try {
    JSON.parse(value)
    return null
  } catch {
    return { invalidJson: true }
  }
}

/** Typed shape for a single parameter FormGroup. */
interface ParameterGroup {
  name: FormControl<string>
  description: FormControl<string | null>
  defaultValue: FormControl<string>
}
