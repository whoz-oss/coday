import { ChangeDetectionStrategy, Component, DestroyRef, inject, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { HttpErrorResponse } from '@angular/common/http'
import { ActivatedRoute, Router } from '@angular/router'
import { ScheduledPrompt } from '@whoz-oss/agentos-api-client'
import {
  ButtonDirective,
  EmptyStateComponent,
  NoticeComponent,
  SectionHeaderComponent,
  SpinnerComponent,
  TableDirective,
  TagComponent,
} from '@whoz-oss/design-system'
import { catchError, forkJoin, of } from 'rxjs'
import { ScheduledPromptStateService } from '../../services/scheduled-prompt-state.service'
import { createRowFilter } from '../../utils/filter-rows'
import { createRowDeletionState } from '../../utils/row-deletion-state'
import { nextRunLabel, scheduleLabel } from '../../utils/schedule-label'
import { RowDeleteActionComponent } from '../row-delete-action/row-delete-action.component'
import { TableFilterComponent } from '../table-filter/table-filter.component'
interface ScheduledPromptRow {
  key: string
  prompt: ScheduledPrompt
  scope: 'platform' | 'namespace'
}
@Component({
  selector: 'agentos-scheduled-prompt-list',
  imports: [
    ButtonDirective,
    EmptyStateComponent,
    NoticeComponent,
    SectionHeaderComponent,
    SpinnerComponent,
    TableDirective,
    TagComponent,
    TableFilterComponent,
    RowDeleteActionComponent,
  ],
  templateUrl: './scheduled-prompt-list.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ScheduledPromptListComponent {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly state = inject(ScheduledPromptStateService)
  protected readonly namespaceId = this.route.snapshot.params['namespaceId'] as string
  protected readonly rows = signal<ScheduledPromptRow[]>([])
  protected readonly isLoading = signal(true)
  protected readonly deletion = createRowDeletionState()
  /** Key of the row whose "Run now" request is pending: its button is disabled meanwhile. */
  protected readonly runningKey = signal<string | null>(null)
  protected readonly runStatus = signal<string | null>(null)
  protected readonly runError = signal<string | null>(null)
  protected readonly rowFilter = createRowFilter(this.rows, (row) =>
    [
      row.prompt.name,
      row.prompt.description,
      this.scheduleLabel(row.prompt),
      row.prompt.enabled ? 'Enabled' : 'Disabled',
      row.scope,
    ]
      .filter(Boolean)
      .join(' ')
  )
  constructor() {
    forkJoin({
      platform: this.state.listPlatform().pipe(catchError(() => of([] as ScheduledPrompt[]))),
      namespace: this.state.listByNamespace(this.namespaceId),
    })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: ({ platform, namespace }) => {
          this.rows.set([
            ...platform.map((prompt, index) => ({
              key: `platform:${prompt.id ?? index}`,
              prompt,
              scope: 'platform' as const,
            })),
            ...namespace.map((prompt, index) => ({
              key: `namespace:${prompt.id ?? index}`,
              prompt,
              scope: 'namespace' as const,
            })),
          ])
          this.isLoading.set(false)
        },
        error: () => this.isLoading.set(false),
      })
  }
  protected openCreateForm(): void {
    void this.router.navigate(['/agentos', this.namespaceId, 'scheduled-prompts', 'new'])
  }
  protected edit(row: ScheduledPromptRow): void {
    if (row.scope === 'platform' || !row.prompt.id) return
    void this.router.navigate(['/agentos', this.namespaceId, 'scheduled-prompts', row.prompt.id, 'edit'])
  }
  protected toggle(row: ScheduledPromptRow): void {
    if (row.scope === 'platform') return
    const request = row.prompt.enabled
      ? this.state.disable(row.prompt.id ?? '')
      : this.state.enable(row.prompt.id ?? '')
    request
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe((updated) =>
        this.rows.update((rows) =>
          rows.map((current) => (current.key === row.key ? { ...current, prompt: updated } : current))
        )
      )
  }
  /** Starts one run now, to test the prompt. The schedule is left as it is. */
  protected runNow(row: ScheduledPromptRow): void {
    if (row.scope === 'platform' || !row.prompt.id || this.runningKey()) return
    this.runningKey.set(row.key)
    this.runStatus.set(null)
    this.runError.set(null)
    this.state
      .runNow(row.prompt.id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          this.runningKey.set(null)
          this.runStatus.set(`Run started for "${row.prompt.name}". A conversation is created for each target user.`)
        },
        error: (err: HttpErrorResponse) => {
          this.runningKey.set(null)
          this.runError.set(err.error?.message ?? `Starting "${row.prompt.name}" failed. Try again.`)
        },
      })
  }

  protected confirmDelete(row: ScheduledPromptRow): void {
    if (row.scope === 'platform' || !row.prompt.id) return
    this.deletion.execute(row.key, {
      request$: this.state.delete(row.prompt.id).pipe(takeUntilDestroyed(this.destroyRef)),
      onSuccess: () => this.rows.update((rows) => rows.filter((current) => current.key !== row.key)),
      errorMessage: `Deleting "${row.prompt.name}" failed. Try again.`,
    })
  }
  protected scheduleLabel(prompt: ScheduledPrompt): string {
    return scheduleLabel(prompt.recurrence)
  }

  /** Next run in local time with its UTC equivalent, or "—" when the prompt is disabled or has none. */
  protected nextRunLabel(prompt: ScheduledPrompt): string {
    return (prompt.enabled && nextRunLabel(prompt.nextRunAt)) || '—'
  }
}
