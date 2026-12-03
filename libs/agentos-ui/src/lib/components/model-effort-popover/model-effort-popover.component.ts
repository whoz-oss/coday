import {
  afterNextRender,
  ChangeDetectionStrategy,
  Component,
  computed,
  ElementRef,
  inject,
  Injector,
  input,
  model,
  output,
  viewChild,
} from '@angular/core'
import { ReasoningEffort } from '@whoz-oss/agentos-api-client'
import {
  IconButtonComponent,
  OptionListComponent,
  OptionListItem,
  SliderComponent,
  SliderStep,
} from '@whoz-oss/design-system'
import { EFFORT_LEVELS, effortLabel } from '../composer-autocomplete/effort-command'
import { ModelChoice, sameModel } from '../composer-autocomplete/model-command'

/** The two faces of the popover: the effort slider, and the list of models reached from its subtitle. */
export type ModelEffortView = 'effort' | 'models'

/** The six levels of the slider, in order, labelled as everywhere else (`/effort`, the chip, the messages). */
const EFFORT_STEPS: ReadonlyArray<SliderStep<ReasoningEffort>> = EFFORT_LEVELS.map((option) => ({
  value: option.effort!,
  label: option.label,
}))

/**
 * ModelEffortPopoverComponent — the content of the popover that the settings chip of a composer opens: the reasoning
 * effort on a stepped slider and, one click away, the AI model in a list with a checkmark on the current one.
 *
 * Presentational: it shows what it is given (the model, the effort — the pending one while a change is being
 * debounced — and the model choices) and says what the user chose; saving, gating and dismissal belong to the host
 * (`agentos-case-settings`). `effortChange` carries a level, or null for the reset; `modelChange` carries the model
 * name, or null for "Default" (each agent uses its own).
 *
 * Accessibility: a `dialog` named "Model and reasoning effort". The effort face holds the slider and the buttons of
 * the subtitle and of the reset; the models face holds a back button and a listbox. The focus moves by itself: to the
 * slider when the popover is created, to the list when the models face opens, back to the subtitle when it closes.
 */
@Component({
  selector: 'agentos-model-effort-popover',
  imports: [IconButtonComponent, OptionListComponent, SliderComponent],
  templateUrl: './model-effort-popover.component.html',
  styleUrl: './model-effort-popover.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ModelEffortPopoverComponent {
  private readonly injector = inject(Injector)

  /** The model in use; null when each agent uses its own. */
  readonly model = input<string | null>(null)

  /** The effort in use (already the pending one while a change is debounced); null when none is set. */
  readonly effort = input<ReasoningEffort | null>(null)

  /** The model choices of the host, the way back to each agent's own model (null model) first. */
  readonly models = input<ModelChoice[]>([])

  /** The face shown. Two-way, so that the host can read it and put the popover back on the slider. */
  readonly view = model<ModelEffortView>('effort')

  /** Prefix of the ids of the popover (`<prefix>-dialog`, `<prefix>-models`). */
  readonly idPrefix = input.required<string>()

  /** A level picked on the slider, or null when the reset was pressed. */
  readonly effortChange = output<ReasoningEffort | null>()

  /** The model picked in the list; null = "Default". */
  readonly modelChange = output<string | null>()

  protected readonly steps = EFFORT_STEPS
  /** Same model as the server matches them (case-insensitively); typed on the values of the list, null included. */
  protected readonly sameModel = (a: string | null, b: string | null): boolean => sameModel(a, b)

  protected readonly dialogId = computed(() => `${this.idPrefix()}-dialog`)
  protected readonly title = computed(() => effortLabel(this.effort()))
  protected readonly modelName = computed(() => this.model()?.trim() || 'Default')

  /** The choices as list entries: "Default" stands for the way back to each agent's own model. */
  protected readonly listItems = computed<OptionListItem<string | null>[]>(() =>
    this.models().map((choice) =>
      choice.model === null
        ? { value: null, label: 'Default', description: 'Recommended set of models' }
        : { value: choice.model, label: choice.label, description: choice.description || undefined }
    )
  )

  private readonly slider = viewChild(SliderComponent)
  private readonly list = viewChild(OptionListComponent)
  private readonly subtitle = viewChild<ElementRef<HTMLButtonElement>>('subtitle')

  constructor() {
    // Opening the popover is creating it: the focus goes to the slider, once rendered.
    afterNextRender(() => this.slider()?.focus(), { injector: this.injector })
  }

  /** Opens the list of models, and puts the focus on it once rendered. */
  protected showModels(): void {
    this.view.set('models')
    afterNextRender(() => this.list()?.focus(), { injector: this.injector })
  }

  /** Back to the slider, the focus on the subtitle that opened the list (what the back button and Escape do). */
  back(): void {
    this.view.set('effort')
    afterNextRender(() => this.subtitle()?.nativeElement.focus(), { injector: this.injector })
  }

  protected onModelPicked(model: string | null): void {
    this.modelChange.emit(model)
    this.back()
  }
}
