import { ChangeDetectionStrategy, Component, computed, inject, input, output } from '@angular/core'
import { Clipboard } from '@angular/cdk/clipboard'
import { RouterLink } from '@angular/router'
import { MatIconModule } from '@angular/material/icon'
import { MatMenuModule } from '@angular/material/menu'
import { MatTooltipModule } from '@angular/material/tooltip'
import { ButtonDirective, IconButtonDirective, SpinnerComponent, SurfaceDirective } from '@whoz-oss/design-system'
import { FactoryStore } from '../../../core/factory.store'
import { FactoryRun } from '../../../core/models'
import { RunProgressComponent } from '../../../shared/ui/run-progress.component'
import { RelativeTimePipe } from '../../../shared/pipes/format.pipes'
import { RunCardView, toRunCardView } from './run-card.view'

export type RunAction = 'conversation' | 'stop' | 'remove' | 'restore' | 'relaunch'

/** @deprecated Use {@link RunAction}. Kept as an alias for compatibility. */
export type SandboxAction = RunAction

/**
 * Renders a single Factory run and owns ALL its actions (Stop, Remove, Restore, Relaunch, Conversation). Every action
 * targets the run by its unique `id` (workflow id): the parent page binds the emitted action to `run.id`, so two runs
 * sharing a display title can never be confused.
 *
 * Every presentation decision lives in {@link toRunCardView}; this component only lays the view out.
 */
@Component({
  selector: 'sf-run-card',
  imports: [
    RouterLink,
    ButtonDirective,
    IconButtonDirective,
    MatIconModule,
    MatMenuModule,
    MatTooltipModule,
    SpinnerComponent,
    SurfaceDirective,
    RunProgressComponent,
    RelativeTimePipe,
  ],
  templateUrl: './run-card.component.html',
  styleUrl: './run-card.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class RunCardComponent {
  readonly run = input.required<FactoryRun>()
  readonly action = output<RunAction>()

  private readonly store = inject(FactoryStore)
  private readonly clipboard = inject(Clipboard)

  /**
   * Reads the store signals (loaded session of this run, last Stop feedback), so the card is re-evaluated on every
   * store refresh. The Stop feedback only concerns the run it targets.
   */
  protected readonly view = computed<RunCardView>(() => {
    const run = this.run()
    const feedback = this.store.stopFeedback()
    return toRunCardView(run, this.store.session(run.id), feedback?.workflowId === run.id ? feedback : null)
  })

  protected copyRunId(): void {
    this.clipboard.copy(this.run().id)
  }
}
