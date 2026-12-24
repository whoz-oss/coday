import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  HostListener,
  computed,
  effect,
  inject,
  signal,
  untracked,
} from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { FormsModule } from '@angular/forms'
import { MatCheckboxModule } from '@angular/material/checkbox'
import { MatIconModule } from '@angular/material/icon'
import { ActivatedRoute, Router, RouterLink } from '@angular/router'
import {
  ControlDirective,
  FormFieldComponent,
  NoticeComponent,
  SpinnerComponent,
  SurfaceDirective,
  TagComponent,
} from '@whoz-oss/design-system'
import { finalize, skip, take } from 'rxjs'
import { MatDialog } from '@angular/material/dialog'
import { ButtonDirective, dsDialogSize } from '@whoz-oss/design-system'
import { FactoryApiError } from '../../core/factory-api.service'
import { provenanceLabel } from '../../core/launch-definitions'
import { WorkflowDefinitionsStateService } from '../../core/workflow-definitions-state.service'
import { ConfirmDialogComponent, ConfirmDialogData } from '../admin/confirm-dialog.component'
import { ShellState } from '../../core/shell-state'
import { WorkflowStepEditorState, legacyAdoption } from '../../core/workflow-step-editor.state'
import { codeVerificationPreset } from '../../core/code-verification-presets'
import { WorkflowDefinitionDiagramComponent } from './workflow-definition-diagram.component'

export function formatJson(value: unknown): string {
  try {
    return JSON.stringify(value, null, 2)
  } catch {
    return String(value)
  }
}

/** Shared block composer and properties editor, backed by immutable definitions. */
@Component({
  selector: 'sf-workflow-detail-page',
  imports: [
    FormsModule,
    ButtonDirective,
    ControlDirective,
    FormFieldComponent,
    MatCheckboxModule,
    MatIconModule,
    NoticeComponent,
    RouterLink,
    SpinnerComponent,
    SurfaceDirective,
    TagComponent,
    WorkflowDefinitionDiagramComponent,
  ],
  templateUrl: './workflow-detail-page.component.html',
  styleUrl: './workflow-detail-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  providers: [WorkflowStepEditorState, WorkflowDefinitionsStateService],
})
export class WorkflowDetailPageComponent {
  readonly state = inject(WorkflowStepEditorState)
  private readonly registry = inject(WorkflowDefinitionsStateService)
  private readonly dialog = inject(MatDialog)
  private readonly destroyRef = inject(DestroyRef)
  protected readonly deleting = signal(false)
  protected readonly deleteError = signal<string | null>(null)
  /** True when the registry marks this version archived (`DEPRECATED`): read-only, unavailable for new runs. */
  protected readonly archived = computed(() => this.state.definition()?.registryStatus === 'DEPRECATED')
  /** Archiving is a registry operation: a definition that only lives in a repository file has none. */
  protected readonly inRegistry = computed(() => {
    const sources = this.state.definition()?.registrySources
    return !sources?.length || sources.includes('REGISTRY')
  })
  protected readonly provenance = computed(() => provenanceLabel(this.state.definition()?.registrySources))
  /** A repository file also holds this version: archiving then only concerns the registry copy. */
  protected readonly hasRepoCopy = computed(() => !!this.state.definition()?.registrySources?.includes('REPO'))
  /** The two buttons of a human gate, in display order. */
  protected readonly checkpointButtons: readonly ('approve' | 'reject')[] = ['approve', 'reject']

  protected deleteWorkflow(): void {
    const definition = this.state.definition()
    if (!definition || this.state.editing() || this.state.creating() || this.state.loading() || this.deleting()) return
    const { workflowType, version } = definition
    if (!workflowType || !version) return
    this.deleting.set(true)
    const repoCopy = this.hasRepoCopy()
    const archiveMessage =
      'Archive this registered version? It will be hidden from the Workflows list by default and can no longer be selected for new runs. Existing runs, including completed, failed, cancelled and destroyed ones, are not deleted or changed and stay readable. Archiving is refused while an active workflow uses this version or an active parent Run may use it from its frozen catalog. To use it again, edit it and save a new version.'
    const data: ConfirmDialogData = {
      title: repoCopy ? 'Archive registry copy' : 'Delete workflow',
      detail: `${definition.title || workflowType} · ${workflowType}@${version}`,
      message: repoCopy
        ? `Only the registry copy is archived. The repository file is not changed and this version stays unavailable for new runs; to use the file, publish it under a new version. ${archiveMessage}`
        : archiveMessage,
      confirmLabel: repoCopy ? 'Archive registry copy' : 'Archive workflow',
      destructive: true,
    }
    this.dialog
      .open<ConfirmDialogComponent, ConfirmDialogData, boolean>(ConfirmDialogComponent, {
        ...dsDialogSize('sm'),
        data,
        autoFocus: 'first-tabbable',
      })
      .afterClosed()
      .pipe(take(1), takeUntilDestroyed(this.destroyRef))
      .subscribe((confirmed) => {
        const current = this.state.definition()
        if (
          confirmed !== true ||
          current?.workflowType !== workflowType ||
          current?.version !== version ||
          this.state.editing()
        ) {
          this.deleting.set(false)
          return
        }
        this.deleteError.set(null)
        this.registry
          .delete(workflowType, version)
          .pipe(
            finalize(() => this.deleting.set(false)),
            takeUntilDestroyed(this.destroyRef)
          )
          .subscribe({
            next: () => {
              void this.router.navigate(this.backLink)
            },
            error: (error: FactoryApiError) => {
              this.deleteError.set(
                `${error.message || 'Unable to delete workflow. Nothing was changed.'}${error.code ? ` (${error.code})` : ''}`
              )
            },
          })
      })
  }
  protected readonly backLink = ['/workflows']
  protected readonly formatJson = formatJson
  protected readonly authoredDefinition = computed(() => {
    const definition = this.state.definition()
    if (!definition) return null
    const { registryStatus: _registryStatus, registrySources: _registrySources, ...authored } = definition
    return { ...authored, steps: authored.steps?.map(({ legacyContract: _legacyContract, ...step }) => step) }
  })
  protected readonly legacyAdoption = legacyAdoption
  protected readonly codeVerificationPreset = codeVerificationPreset
  protected readonly workflowType: string
  protected readonly version: string

  constructor() {
    const shell = inject(ShellState)
    effect(() => {
      const saved = this.state.saved()
      untracked(() => {
        const definition = this.state.definition()
        if (saved && !this.state.editing() && definition) {
          shell.crumbs.set([
            { label: 'Workflows', link: '/workflows' },
            { label: `${definition.workflowType}@${definition.version}`, mono: true },
          ])
          void this.router.navigate(['/workflows', definition.workflowType, definition.version], { replaceUrl: true })
        }
      })
    })
    const route = inject(ActivatedRoute)
    const snapshot = route.snapshot
    const params = snapshot.paramMap
    const creating = snapshot.data?.['create'] === true
    this.workflowType = params.get('type') ?? ''
    this.version = params.get('version') ?? ''
    // A repository-only definition is read through the destination that holds its file.
    const namespaceId = snapshot.queryParamMap?.get('namespaceId') || undefined
    inject(ShellState).crumbs.set([
      { label: 'Workflows', link: '/workflows' },
      { label: creating ? 'New workflow' : `${this.workflowType}@${this.version}`, mono: true },
    ])
    if (creating) this.state.startNew()
    else this.state.load(this.workflowType, this.version, namespaceId)

    // Angular reuses this component when only a definition's route parameters change.
    route.paramMap?.pipe(skip(1), takeUntilDestroyed()).subscribe((params) => {
      const type = params.get('type') ?? ''
      const version = params.get('version') ?? ''
      const current = this.state.definition()
      if (!creating && type && version && (current?.workflowType !== type || current?.version !== version)) {
        shell.crumbs.set([
          { label: 'Workflows', link: '/workflows' },
          { label: `${type}@${version}`, mono: true },
        ])
        this.deleteError.set(null)
        this.state.load(type, version, route.snapshot.queryParamMap?.get('namespaceId') || undefined)
      }
    })
  }

  @HostListener('window:beforeunload', ['$event'])
  protected beforeUnload(event: BeforeUnloadEvent): void {
    if (this.state.dirty() || this.state.saving()) event.preventDefault()
  }

  canLeave(): boolean {
    return !this.state.saving() && (!this.state.dirty() || window.confirm('Discard unsaved workflow changes?'))
  }

  protected cancel(): void {
    if (this.canLeave()) {
      const creating = this.state.creating()
      this.state.cancel()
      if (creating) void this.router.navigate(this.backLink)
    }
  }

  private readonly router = inject(Router)

  protected dependencyLabel(id: string): string {
    const step = this.state.definition()?.steps?.find((candidate) => candidate.id === id)
    return step ? `${step.name} (${id})` : id
  }

  protected updateAction(field: 'entry' | 'exit', index: number, value: string): void {
    const draft = this.state.draft()
    if (!draft) return
    this.state.update(
      field,
      draft[field].map((item, position) => (position === index ? value : item))
    )
  }

  protected addAction(field: 'entry' | 'exit'): void {
    const draft = this.state.draft()
    if (draft) this.state.update(field, [...draft[field], ''])
  }

  protected removeAction(field: 'entry' | 'exit', index: number): void {
    const draft = this.state.draft()
    if (draft)
      this.state.update(
        field,
        draft[field].filter((_, position) => position !== index)
      )
  }
}
