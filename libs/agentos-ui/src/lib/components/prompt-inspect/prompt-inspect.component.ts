import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, computed, inject, signal } from '@angular/core'
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop'
import { ActivatedRoute, Router, RouterLink } from '@angular/router'
import { Prompt } from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT, TagComponent } from '@whoz-oss/design-system'
import { NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { PromptStateService } from '../../services/prompt-state.service'
import { UserStateService } from '../../services/user-state.service'
import { downloadTextFile } from '../../utils/download-text-file'

/**
 * PromptInspectComponent — read-only view of a single prompt, open to every role (the server read needs READ, and
 * platform prompts are readable by any authenticated user).
 *
 * Routes:
 * - `/:namespaceId/prompts/:promptId/inspect`
 * - `/admin/prompts/:promptId/inspect`
 */
@Component({
  selector: 'agentos-prompt-inspect',
  imports: [RouterLink, DS_PAGE_KIT, TagComponent],
  templateUrl: './prompt-inspect.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PromptInspectComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly promptState = inject(PromptStateService)
  private readonly namespaceRole = inject(NamespaceRoleStateService)
  private readonly userState = inject(UserStateService)

  protected readonly namespaceId: string | undefined = this.route.snapshot.params['namespaceId'] as string | undefined
  protected readonly promptId = this.route.snapshot.params['promptId'] as string

  /** True when viewing from the platform admin section (no namespaceId in route). */
  protected readonly isPlatformMode = !this.namespaceId

  /**
   * Edit and export both need the server's MAINTAIN level (unlike skills, whose export needs only READ). On a
   * platform prompt only a super-admin holds it, and this page is open to every user.
   */
  protected readonly canMaintain = this.namespaceId
    ? toSignal(this.namespaceRole.canMaintainNamespace$(this.namespaceId), { initialValue: false })
    : computed(() => this.userState.currentUser()?.isAdmin === true)

  protected readonly isLoading = signal(true)
  protected readonly hasError = signal(false)
  protected readonly prompt = signal<Prompt | null>(null)

  protected readonly isExporting = signal(false)
  protected readonly exportError = signal<string | null>(null)

  ngOnInit(): void {
    this.promptState
      .getById(this.promptId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (prompt) => {
          this.prompt.set(prompt)
          this.isLoading.set(false)
        },
        error: () => {
          this.hasError.set(true)
          this.isLoading.set(false)
        },
      })
  }

  protected editRoute(): string[] {
    return this.isPlatformMode
      ? ['/agentos', 'admin', 'prompts', this.promptId, 'edit']
      : ['/agentos', this.namespaceId!, 'prompts', this.promptId, 'edit']
  }

  protected back(): void {
    void this.router.navigate(
      this.isPlatformMode ? ['/agentos', 'admin', 'prompts'] : ['/agentos', this.namespaceId!, 'prompts']
    )
  }

  protected exportYaml(): void {
    const prompt = this.prompt()
    if (!prompt?.id || this.isExporting()) return

    this.isExporting.set(true)
    this.exportError.set(null)
    this.promptState
      .exportAsYaml(prompt.id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (yaml) => {
          downloadTextFile(yaml, `${prompt.name}.yaml`)
          this.isExporting.set(false)
        },
        error: () => {
          this.isExporting.set(false)
          this.exportError.set('Exporting this prompt as YAML failed. Try again.')
        },
      })
  }
}
