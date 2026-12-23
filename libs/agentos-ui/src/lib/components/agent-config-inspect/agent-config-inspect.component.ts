import { ChangeDetectionStrategy, Component, computed, DestroyRef, inject, OnInit, signal } from '@angular/core'
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop'
import { ActivatedRoute, Router, RouterLink } from '@angular/router'
import {
  AgentConfigControllerService,
  AgentConfigExportService,
  AgentDefinition,
  AgentDefinitionToolSummary,
} from '@whoz-oss/agentos-api-client'
import { DisclosureComponent, DS_PAGE_KIT } from '@whoz-oss/design-system'
import { MarkdownPipe } from '../../pipes/markdown.pipe'
import { NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { UserStateService } from '../../services/user-state.service'
import { downloadTextFile } from '../../utils/download-text-file'

/**
 * AgentConfigInspectComponent — read-only view of a resolved AgentDefinition.
 *
 * Calls `getDefinitionAgentConfig(agentConfigId)` and displays the result
 * in structured sections:
 * - General info (resolved model, provider, flags)
 * - Instructions (collapsible if present)
 * - Tools list (each tool expandable to show its JSON input schema)
 *
 * Route: `/:namespaceId/agent-configs/:agentConfigId/inspect`
 * Navigates back to `/:namespaceId/agent-configs` on cancel.
 */
@Component({
  selector: 'agentos-agent-config-inspect',
  imports: [RouterLink, MarkdownPipe, DS_PAGE_KIT, DisclosureComponent],
  templateUrl: './agent-config-inspect.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AgentConfigInspectComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly agentConfigController = inject(AgentConfigControllerService)
  private readonly exportService = inject(AgentConfigExportService)
  private readonly namespaceRole = inject(NamespaceRoleStateService)
  private readonly userState = inject(UserStateService)

  protected readonly namespaceId: string | undefined = this.route.snapshot.params['namespaceId'] as string | undefined
  protected readonly agentConfigId = this.route.snapshot.params['agentConfigId'] as string

  /** True when viewing a platform-level config (no namespaceId in route). */
  protected readonly isPlatformMode = !this.namespaceId

  /**
   * Editing and exporting need the server's MAINTAIN level. On a platform config only a super-admin holds it (a
   * namespace Maintainer's rights stop at its own namespace), and this page is open to every user.
   */
  protected readonly canMaintain = this.namespaceId
    ? toSignal(this.namespaceRole.canMaintainNamespace$(this.namespaceId), { initialValue: false })
    : computed(() => this.userState.currentUser()?.isAdmin === true)

  protected readonly isLoading = signal(true)
  protected readonly hasError = signal(false)
  protected readonly definition = signal<AgentDefinition | null>(null)

  /** Export state of the YAML download button, and the reason a refused export failed. */
  protected readonly isExporting = signal(false)
  protected readonly exportError = signal<string | null>(null)

  /** Tracks which tool rows are expanded (by tool name). */
  protected readonly expandedTools = signal<Set<string>>(new Set())

  /**
   * The skills this agent's selectors resolved to, server-side.
   *
   * Defaults to an empty list rather than trusting the field: the generated model
   * declares it required, but a backend older than the field answers without it.
   */
  protected readonly resolvedSkills = computed(() => this.definition()?.skills ?? [])

  /** Whether the system prompt section is collapsed. */
  protected readonly systemPromptCollapsed = signal(true)

  /** Whether the instructions section is collapsed. */
  protected readonly instructionsCollapsed = signal(true)

  ngOnInit(): void {
    this.agentConfigController
      .getDefinitionAgentConfig(this.agentConfigId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (def) => {
          this.definition.set(def)
          this.isLoading.set(false)
        },
        error: () => {
          this.hasError.set(true)
          this.isLoading.set(false)
        },
      })
  }

  protected toggleTool(tool: AgentDefinitionToolSummary): void {
    this.expandedTools.update((current) => {
      const next = new Set(current)
      if (next.has(tool.name)) {
        next.delete(tool.name)
      } else {
        next.add(tool.name)
      }
      return next
    })
  }

  protected isToolExpanded(tool: AgentDefinitionToolSummary): boolean {
    return this.expandedTools().has(tool.name)
  }

  protected toggleSystemPrompt(): void {
    this.systemPromptCollapsed.update((v) => !v)
  }

  protected toggleInstructions(): void {
    this.instructionsCollapsed.update((v) => !v)
  }

  /**
   * Parse and pretty-print the JSON input schema string.
   * Falls back to the raw string if parsing fails.
   */
  protected formatSchema(rawSchema: string): string {
    try {
      return JSON.stringify(JSON.parse(rawSchema), null, 2)
    } catch {
      return rawSchema
    }
  }

  /** Route to the edit form for this agent config. */
  protected editRoute(): string[] {
    if (this.isPlatformMode) {
      return ['/agentos', 'admin', 'agent-configs', this.agentConfigId, 'edit']
    }
    return ['/agentos', this.namespaceId!, 'agent-configs', this.agentConfigId, 'edit']
  }

  protected back(): void {
    if (this.isPlatformMode) {
      this.router.navigate(['/agentos', 'admin', 'agent-configs'])
    } else {
      this.router.navigate(['/agentos', this.namespaceId, 'agent-configs'])
    }
  }

  /**
   * Downloads the agent config as YAML, the same file the edit form exports. The export needs MAINTAIN
   * on the agent (a super-admin on a platform row), so a refused caller sees it inline, not a silent failure.
   */
  protected exportYaml(): void {
    const def = this.definition()
    if (!def || this.isExporting()) return

    this.isExporting.set(true)
    this.exportError.set(null)
    this.exportService
      .exportAsYaml(this.agentConfigId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (yaml) => {
          downloadTextFile(yaml, `${def.name}.yaml`)
          this.isExporting.set(false)
        },
        error: (err: { status?: number }) => {
          this.isExporting.set(false)
          this.exportError.set(
            err.status === 403 || err.status === 404
              ? 'Exporting this agent config as YAML requires edit rights on it.'
              : 'Exporting this agent config as YAML failed. Try again.'
          )
        },
      })
  }
}
