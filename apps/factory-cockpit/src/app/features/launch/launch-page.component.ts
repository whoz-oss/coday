import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  computed,
  effect,
  inject,
  signal,
  untracked,
} from '@angular/core'
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop'
import {
  AbstractControl,
  FormControl,
  FormGroup,
  NonNullableFormBuilder,
  ReactiveFormsModule,
  ValidationErrors,
  ValidatorFn,
  Validators,
} from '@angular/forms'
import { Router, RouterLink } from '@angular/router'
import { MatFormFieldModule } from '@angular/material/form-field'
import { MatIconModule } from '@angular/material/icon'
import { MatInputModule } from '@angular/material/input'
import { MatSelectModule } from '@angular/material/select'
import { ButtonDirective, NoticeComponent, SurfaceDirective } from '@whoz-oss/design-system'
import { FactoryApiError, WorkflowInputDefinition } from '../../core/factory-api.service'
import { LaunchStateService } from '../../core/launch-state.service'
import { FactoryStore } from '../../core/factory.store'
import {
  INTEGER_PATTERN,
  TICKET_PATTERN,
  blockedReasonLabel,
  declaredInputs,
  provenanceLabel,
} from '../../core/launch-definitions'
import { ShellState } from '../../core/shell-state'

/** Human-readable, non-fabricated launch error message. */
export function formatLaunchError(error: FactoryApiError | null | undefined): string {
  const code = error?.code ?? 'UNKNOWN_ERROR'
  const message = error?.message?.trim()
  return message ? `${message} (${code})` : `Launch failed (${code}).`
}

/** A required input must hold something other than whitespace. */
const notBlank: ValidatorFn = (control: AbstractControl): ValidationErrors | null =>
  String(control.value ?? '').trim() ? null : { required: true }

/** Format check on the trimmed value; an empty value is left to `required`. */
function trimmedPattern(pattern: RegExp): ValidatorFn {
  return (control: AbstractControl): ValidationErrors | null => {
    const value = String(control.value ?? '').trim()
    return !value || pattern.test(value) ? null : { pattern: true }
  }
}

/**
 * Validators of one declared input. The legacy ticket (a definition without an `inputs` key) keeps its historical
 * free-text contract: only the 64-character cap, no format check.
 */
function inputValidators(input: WorkflowInputDefinition, legacy: boolean): ValidatorFn[] {
  const validators: ValidatorFn[] = []
  if (input.required) validators.push(notBlank)
  if (legacy) validators.push(Validators.maxLength(64))
  else if (input.type === 'integer') validators.push(trimmedPattern(INTEGER_PATTERN))
  else if (input.type === 'ticket') validators.push(trimmedPattern(TICKET_PATTERN))
  else validators.push(Validators.maxLength(256))
  return validators
}

/**
 * Dedicated `/launch` screen using Factory's canonical create-and-submit use
 * case. Factory owns workflow identity and execution attribution.
 *
 * The user picks a workflow by name: the latest published version is preselected and changing it is an optional,
 * secondary control. The workstream comes from the Workstreams selector (remembered across visits) and is only
 * asked for when there is no usable context. The form renders exactly the inputs the selected definition declares.
 * The cockpit still submits the exact `definitionVersion` + `definitionHash` of the chosen definition.
 * The workflow catalog (registry + repository files) belongs to a destination: it is loaded when a workstream is
 * chosen and reloaded when it changes, and no workflow is offered before that.
 * A backend failure keeps the form visible and surfaces a readable notice.
 */
@Component({
  selector: 'sf-launch-page',
  imports: [
    ReactiveFormsModule,
    RouterLink,
    ButtonDirective,
    NoticeComponent,
    SurfaceDirective,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatSelectModule,
  ],
  templateUrl: './launch-page.component.html',
  styleUrl: './launch-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  providers: [LaunchStateService],
})
export class LaunchPageComponent {
  private readonly launchState = inject(LaunchStateService)
  private readonly store = inject(FactoryStore)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)

  protected readonly definitions = this.launchState.definitions
  protected readonly workflows = this.launchState.workflows
  /** Versions listed but not launchable: shown disabled, with the reason. */
  protected readonly blocked = this.launchState.blocked
  protected readonly namespaces = this.launchState.namespaces
  protected readonly submitting = this.launchState.submitting
  protected readonly successMessage = signal<string | null>(null)
  protected readonly errorMessage = signal<string | null>(null)
  protected readonly definitionsLoading = this.launchState.definitionsLoading
  protected readonly definitionsError = computed(() => this.launchState.definitionsError()?.message ?? null)
  protected readonly launchTargetsLoading = this.launchState.loading
  protected readonly launchTargetsError = computed(() => this.launchState.namespacesError()?.message ?? null)
  /** The version selector is secondary: hidden until the user asks to change the version. */
  protected readonly showVersions = signal(false)

  protected readonly provenanceLabel = provenanceLabel
  protected readonly blockedReasonLabel = blockedReasonLabel

  protected readonly form = inject(NonNullableFormBuilder).group({
    workflowType: ['', Validators.required],
    /** `''` means the latest published version. */
    version: [''],
    namespaceId: ['', Validators.required],
    initialRequest: ['', Validators.maxLength(4000)],
  })

  private readonly selectedWorkflowType = toSignal(this.form.controls.workflowType.valueChanges, {
    initialValue: this.form.controls.workflowType.value,
  })
  private readonly selectedVersion = toSignal(this.form.controls.version.valueChanges, {
    initialValue: this.form.controls.version.value,
  })
  private readonly selectedNamespace = toSignal(this.form.controls.namespaceId.valueChanges, {
    initialValue: this.form.controls.namespaceId.value,
  })

  protected readonly selectedWorkflow = computed(
    () => this.workflows().find((workflow) => workflow.workflowType === this.selectedWorkflowType()) ?? null
  )
  /** The definition that will be launched: the chosen version, else the latest of the selected workflow. */
  protected readonly selectedDefinition = computed(() => {
    const workflow = this.selectedWorkflow()
    if (!workflow) return null
    const version = this.selectedVersion()
    return (
      (version ? workflow.versions.find((item) => item.version === version) : undefined) ?? workflow.versions[0] ?? null
    )
  })
  protected readonly selectedInputs = computed(() => declaredInputs(this.selectedDefinition()))
  protected readonly versionSummary = computed(() => {
    const definition = this.selectedDefinition()
    const latest = this.selectedWorkflow()?.versions[0]
    if (!definition) return ''
    const summary = definition === latest ? `Latest version ${definition.version}` : `Version ${definition.version}`
    return `${summary} · ${provenanceLabel(definition.sources)}`
  })
  protected readonly canChangeVersion = computed(() => (this.selectedWorkflow()?.versions.length ?? 0) > 1)

  /**
   * The workstream the run starts in: the one picked in the Workstreams selector when it is accessible, else the
   * only workstream available, else none (the user then chooses).
   */
  protected readonly targetNamespaceId = computed(() => {
    const namespaces = this.namespaces()
    const selected = this.store.selectedNamespaceId()
    if (selected && namespaces.some((item) => item.id === selected)) return selected
    return namespaces.length === 1 ? (namespaces[0]?.id ?? null) : null
  })
  protected readonly showNamespaceField = computed(
    () => !this.launchTargetsLoading() && this.targetNamespaceId() === null && this.namespaces().length > 1
  )
  /** The destination whose catalog is offered: the contextual workstream, else the one picked in the form. */
  private readonly destinationNamespaceId = computed(
    () => this.targetNamespaceId() ?? (this.selectedNamespace() || null)
  )
  /** The workflows depend on the destination: they cannot be picked while the user still has to choose one. */
  protected readonly awaitingWorkstream = computed(
    () => this.showNamespaceField() && this.destinationNamespaceId() === null
  )

  /** One control per declared input, rebuilt when the selected definition changes (same-named values are kept). */
  private currentInputs: FormGroup<Record<string, FormControl<string>>> | null = null
  protected readonly inputsGroup = computed(() => {
    const { inputs, legacy } = this.selectedInputs()
    const previous = this.currentInputs?.getRawValue() ?? {}
    const group = new FormGroup<Record<string, FormControl<string>>>(
      Object.fromEntries(
        inputs.map((input) => [
          input.name,
          new FormControl(previous[input.name] ?? '', {
            nonNullable: true,
            validators: inputValidators(input, legacy),
          }),
        ])
      )
    )
    this.currentInputs = group
    return group
  })

  constructor() {
    inject(ShellState).crumbs.set([{ label: 'Workstreams', link: '/workstreams' }, { label: 'Launch a run' }])
    this.launchState.loadOptions()
    effect(() => {
      const target = this.targetNamespaceId()
      if (target) this.form.controls.namespaceId.setValue(target)
    })
    effect(() => {
      // The catalog is per destination: reload it whenever the destination changes.
      const namespaceId = this.destinationNamespaceId()
      untracked(() =>
        namespaceId ? this.launchState.loadDefinitions(namespaceId) : this.launchState.clearDefinitions()
      )
    })
    effect(() => {
      // Keeps the selection coherent with the catalog on offer: a workflow (or version) the destination does not
      // offer is dropped, and a single launchable workflow is preselected.
      const workflows = this.workflows()
      if (this.definitionsLoading()) return
      untracked(() => {
        const { workflowType, version } = this.form.getRawValue()
        const selected = workflows.find((workflow) => workflow.workflowType === workflowType)
        if (workflowType && !selected) {
          this.form.patchValue({ workflowType: '', version: '' })
          this.showVersions.set(false)
        } else if (version && !selected?.versions.some((item) => item.version === version)) {
          this.form.controls.version.setValue('')
        }
        if (workflows.length === 1 && !this.form.controls.workflowType.value) {
          this.form.controls.workflowType.setValue(workflows[0]?.workflowType ?? '')
        }
      })
    })
    effect(() => {
      const locked = this.awaitingWorkstream()
      untracked(() => {
        const control = this.form.controls.workflowType
        if (locked && control.enabled) control.disable()
        else if (!locked && control.disabled) control.enable()
      })
    })
  }

  protected inputControl(name: string): FormControl<string> {
    return this.inputsGroup().controls[name] as FormControl<string>
  }

  /** Another workflow starts again from its latest version. */
  protected onWorkflowChange(): void {
    this.form.controls.version.setValue('')
    this.showVersions.set(false)
  }

  protected toggleVersions(): void {
    this.showVersions.update((open) => !open)
  }

  /** Invoke the single Factory-owned create-and-submit use case. */
  protected onSubmit(): void {
    if (this.submitting()) return
    const inputs = this.inputsGroup()
    if (this.form.invalid || inputs.invalid) {
      this.form.markAllAsTouched()
      inputs.markAllAsTouched()
      return
    }

    const { namespaceId, initialRequest } = this.form.getRawValue()
    const definition = this.selectedDefinition()
    if (this.definitionsLoading() || this.definitionsError() || !definition) {
      this.errorMessage.set('Select an available workflow version before launching.')
      return
    }
    if (
      this.launchTargetsLoading() ||
      this.launchTargetsError() ||
      !this.namespaces().some((item) => item.id === namespaceId)
    ) {
      this.errorMessage.set('Select an available namespace before launching.')
      return
    }
    const trimmedInitialRequest = initialRequest.trim()
    const parameters: Record<string, string | number> = {}
    for (const input of this.selectedInputs().inputs) {
      const value = inputs.getRawValue()[input.name]?.trim() ?? ''
      if (value)
        parameters[input.name] = input.type === 'integer' && !this.selectedInputs().legacy ? Number(value) : value
    }
    this.submitting.set(true)
    this.successMessage.set(null)
    this.errorMessage.set(null)

    this.launchState
      .launch({
        namespaceId,
        workflowType: definition.workflowType!,
        definitionVersion: definition.version!,
        definitionHash: definition.definitionHash!,
        ...(trimmedInitialRequest ? { initialRequest: trimmedInitialRequest } : {}),
        ...(Object.keys(parameters).length ? { parameters } : {}),
      })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (response) => {
          const submissionId = response?.submissionId
          this.successMessage.set(submissionId ? `Launch accepted (id: ${submissionId})` : 'Launch accepted.')
          this.store.selectNamespace(namespaceId)
          this.store.refresh()
          void this.router.navigate(['/sessions', response.workflowId], { queryParams: { namespaceId } })
        },
        error: (error: FactoryApiError) => {
          this.errorMessage.set(formatLaunchError(error))
        },
      })
  }
}
