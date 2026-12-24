import { ChangeDetectionStrategy, Component, computed, effect, inject, untracked } from '@angular/core'
import { RouterLink } from '@angular/router'
import { MatIconModule } from '@angular/material/icon'
import { MatSlideToggleModule } from '@angular/material/slide-toggle'
import {
  ButtonDirective,
  EmptyStateComponent,
  NoticeComponent,
  SpinnerComponent,
  SurfaceDirective,
  TagComponent,
} from '@whoz-oss/design-system'
import { WorkflowDefinition, WorkflowDefinitionDiagnostic } from '../../core/factory-api.service'
import { FactoryStore } from '../../core/factory.store'
import { blockedReasonLabel, provenanceLabel, sourceHashes } from '../../core/launch-definitions'
import { ShellState } from '../../core/shell-state'
import { WorkflowDefinitionsStateService } from '../../core/workflow-definitions-state.service'

/** Source-level diagnostic: the repository of a namespace could not be read at all. Informational, not a file problem. */
const REPOSITORY_UNAVAILABLE = 'WORKFLOW_REPOSITORY_UNAVAILABLE'

/**
 * Read-only catalog of workflow definitions, from the organization registry and from the repository files of the
 * selected workstream (the global view when none is selected).
 *
 * Each card is a router link navigating to the detail page
 * (`/workflows/:type/:version`) with a dependency diagram and per-step instructions editor.
 * There is no in-place expansion: the list stays flat and stable.
 *
 * Unavailable repository sources are shown as information (they do not block the loaded workflows); only genuine
 * file and definition problems are shown as warnings.
 */
@Component({
  selector: 'sf-workflows-page',
  imports: [
    RouterLink,
    ButtonDirective,
    EmptyStateComponent,
    MatIconModule,
    MatSlideToggleModule,
    NoticeComponent,
    SpinnerComponent,
    SurfaceDirective,
    TagComponent,
  ],
  templateUrl: './workflows-page.component.html',
  styleUrl: './workflows-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  providers: [WorkflowDefinitionsStateService],
})
export class WorkflowsPageComponent {
  private readonly state = inject(WorkflowDefinitionsStateService)
  private readonly store = inject(FactoryStore)

  protected readonly definitions = this.state.definitions
  protected readonly diagnostics = this.state.diagnostics
  /** Genuine repository file / definition problems, shown as a warning. */
  protected readonly problems = computed(() => this.diagnostics().filter((d) => d.code !== REPOSITORY_UNAVAILABLE))
  /** Namespaces whose repository could not be loaded, shown as information. */
  protected readonly unavailableSources = computed(() =>
    this.diagnostics().filter((d) => d.code === REPOSITORY_UNAVAILABLE)
  )
  protected readonly loading = this.state.loading
  protected readonly showArchived = this.state.showArchived
  protected readonly error = computed(
    () => this.state.error()?.message?.trim() || (this.state.error() ? 'Unable to load workflow definitions.' : null)
  )

  constructor() {
    inject(ShellState).crumbs.set([{ label: 'Workflows' }])
    // The catalog follows the selected workstream; no selection is the global view.
    effect(() => {
      const namespaceId = this.store.selectedNamespaceId()
      untracked(() => this.state.load(namespaceId))
    })
  }

  /**
   * Names the namespace of an unavailable repository source: readable name when known, its id otherwise, and an honest
   * generic text when the backend sent no namespace.
   */
  protected unavailableSourceLabel(diagnostic: WorkflowDefinitionDiagnostic): string {
    const id = diagnostic.namespaceId?.trim()
    if (!id) return 'Namespace not identified'
    const names = this.store.namespaces()
    // The global backend view lower-cases ids while the store keeps them as AgentOS sent them.
    const name = names.get(id) ?? [...names.entries()].find(([key]) => key.toLowerCase() === id.toLowerCase())?.[1]
    return name && name !== id ? `${name} (${id})` : `Namespace ${id}`
  }

  /** Reload the catalog of the current workstream (or the global view). */
  protected load(): void {
    this.state.load()
  }

  /** Toggle the display of archived definitions; the list is reloaded from the backend. */
  protected setShowArchived(value: boolean): void {
    this.state.setShowArchived(value)
  }

  protected isArchived(definition: WorkflowDefinition): boolean {
    return definition.status === 'DEPRECATED'
  }

  protected provenance(definition: WorkflowDefinition): string {
    return provenanceLabel(definition.sources)
  }

  protected isConflict(definition: WorkflowDefinition): boolean {
    return definition.conflict === true
  }

  /** Both hashes of a conflict, shortened and named by source, e.g. `Registry dddddddddddd · Repo eeeeeeeeeeee`. */
  protected conflictHashes(definition: WorkflowDefinition): string {
    const short = (hash: string | null): string => (hash ? hash.slice(0, 12) : 'unknown')
    const { registry, repo } = sourceHashes(definition)
    return `Registry ${short(registry)} · Repo ${short(repo)}`
  }

  /** Why a conflicting definition cannot be launched; empty when it can. */
  protected blockedReason(definition: WorkflowDefinition): string {
    return definition.launchable === false ? blockedReasonLabel(definition.blockedReason) : ''
  }

  /** Tooltip of the conflict chip: both hashes, shortened. */
  protected conflictHint(definition: WorkflowDefinition): string {
    const short = (hash: string | null): string => (hash ? hash.slice(0, 12) : 'unknown')
    const { registry, repo } = sourceHashes(definition)
    return `Registry and repository hold different content for this version. Registry ${short(registry)}, repository ${short(repo)}.`
  }

  protected definitionKey(definition: WorkflowDefinition): string {
    return `${definition.workflowType ?? ''}@${definition.version ?? ''}`
  }

  protected definitionTitle(definition: WorkflowDefinition): string {
    const title = typeof definition['title'] === 'string' ? definition['title'].trim() : ''
    const type = typeof definition.workflowType === 'string' ? definition.workflowType.trim() : ''
    return title || type || 'Definition without type'
  }

  /** Short, display-only rendering of the definition hash. */
  protected shortHash(definition: WorkflowDefinition): string {
    const hash = typeof definition.definitionHash === 'string' ? definition.definitionHash.trim() : ''
    if (!hash) return '—'
    return hash.length > 12 ? `${hash.slice(0, 12)}…` : hash
  }

  /** Router link segments for the detail page of a definition. */
  protected detailLink(definition: WorkflowDefinition): string[] {
    // Angular's RouterLink encodes each segment automatically -- raw values only.
    return ['/workflows', String(definition.workflowType ?? ''), String(definition.version ?? '')]
  }

  /** A definition that only lives in a repository is read through the destination that holds the file. */
  protected detailQueryParams(definition: WorkflowDefinition): { namespaceId: string } | null {
    const registry = !definition.sources?.length || definition.sources.includes('REGISTRY')
    const namespaceId = definition.namespaceIds?.[0]
    return !registry && namespaceId ? { namespaceId } : null
  }
}
