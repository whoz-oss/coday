import { DOCUMENT } from '@angular/common'
import {
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  ElementRef,
  inject,
  input,
  NgZone,
  OnDestroy,
  output,
  signal,
  untracked,
  viewChild,
} from '@angular/core'
import { EffectiveSettings, ReasoningEffort } from '@whoz-oss/agentos-api-client'
import { ComposerAutocompleteService } from '../composer-autocomplete/composer-autocomplete.service'
import { EffortOption, effortOption } from '../composer-autocomplete/effort-command'
import { AGENT_MODEL_CHOICE, ModelChoice, sameModel } from '../composer-autocomplete/model-command'
import { EffortAutocompleteComponent } from '../effort-autocomplete/effort-autocomplete.component'
import { ModelAutocompleteComponent } from '../model-autocomplete/model-autocomplete.component'
import { ModelEffortPopoverComponent } from '../model-effort-popover/model-effort-popover.component'
import { RecentModelsService } from '../../services/recent-models.service'
import { chipText, chipView } from './effective-settings-label'

/** Source of the id prefix of each instance. */
let nextInstanceId = 0

/** Keys that open the popover of a closed chip (Enter and Space would otherwise click it, which does the same). */
const OPENING_KEYS: ReadonlySet<string> = new Set(['ArrowDown', 'Enter', ' '])

/** How long the slider must rest before its level is saved: a run of key presses is one change, not one per step. */
export const EFFORT_COMMIT_DELAY_MS = 300

/** The tooltip of the chip when nothing says why it is inert. */
const DEFAULT_CHIP_TITLE =
  'Reasoning effort and AI model of this case. Click to change them, or type /effort or /model. The effort is not applied to Anthropic and Gemini models.'

/** What takes the focus by itself inside the popover: a mousedown on anything else must not move it away. */
const FOCUSABLE = 'button, input, select, textarea, [tabindex], [role="slider"], [role="listbox"]'

/**
 * CaseSettingsComponent — the chip of a composer that shows the reasoning effort and the model of a case, and the
 * popover it opens to change them.
 *
 * Shared by the case chat (where a choice is saved on the case) and the case home (where it is held until the
 * case is created): the host owns the sink, this component owns what the user sees. One chip, `<effort> · <model>`,
 * opens one popover (`agentos-model-effort-popover`), a single keyboard-first surface: a search field (focused on
 * opening), the list of models (the recent ones first, see [RecentModelsService]) and the effort on a stepped slider,
 * which is greyed out when the model in use takes no effort. Choosing a model saves it, closes the popover and gives
 * the focus back to the chip. The typed commands keep their own, inline, pickers: `/model` and `/effort` fill the
 * suggestions of the host's [ComposerAutocompleteService], which this component renders above the composer; the
 * picker components are exposed so that the host can hand them to `ComposerAutocompleteService.onKeydown`. The
 * popover follows the same gating and the same model list as the commands, read through that service, so that a
 * host enables both with the same two calls.
 *
 * Place it in the actions row of a composer: the host element generates no box, so the chip takes part in the row.
 * The popover is anchored on the chip (it opens just above it, left-aligned); the pickers of the typed commands are
 * positioned against the composer (the nearest positioned ancestor), above it.
 *
 * The effort is saved once the slider has rested for a moment ([EFFORT_COMMIT_DELAY_MS]), and at once when the
 * popover closes or this component is destroyed; until then the level of the slider is the one shown. The reset
 * button saves at once. A model is saved as soon as it is picked.
 *
 * Effective settings: when the host gives [effective] (what the server resolves for the agent that answers the next
 * message), the chip shows that model (its API name) and effort instead of "agent default", and a value the case did
 * not choose is shown in italic, so that it reads as inherited rather than chosen. The effort is left out when the
 * model takes none, and reads `auto` when the model keeps the provider's own level. The tooltip names the agent and the
 * alias. Without [effective] (loading, or nothing resolves) the chip keeps its usual display. What the case stores does
 * not change: Default stays a null model and a null effort. When the case chose no effort, the popover shows the
 * inherited level on its slider (display only: nothing is saved until the user moves the slider).
 *
 * Dismissal: while the popover or a picker is open, a pointerdown outside this component (its chip, popover and
 * pickers are inside) closes it, and so does Escape anywhere, without changing the model. The textarea delegation of
 * [ComposerAutocompleteService.onKeydown] only sees the keys typed in the textarea, not those typed with the focus in
 * the popover. The two document listeners are registered once, in the capture phase, and return at once while nothing
 * is open: the capture phase lets the Escape that closes a popover be stopped before it reaches a surrounding drawer,
 * and a permanent registration does not depend on when an effect would run. They are registered outside the zone, so
 * that a key or a click elsewhere does not trigger a change detection; closing re-enters it. Clicking the chip of the
 * open popover closes it, and so does the focus leaving for something outside. Up to 600px wide the popover and the
 * pickers are a bottom sheet over a backdrop.
 *
 * Accessibility: the chip is a button with `aria-haspopup="dialog"`, `aria-expanded` and, while open,
 * `aria-controls`; its accessible name contains the text it shows. ArrowDown, Enter and Space open the popover, and
 * the focus moves to its search field; Escape gives it back to the chip. A popover or picker opened by the `/model` or
 * `/effort` command keeps the focus in the textarea, which owns the keyboard then.
 */
@Component({
  selector: 'agentos-case-settings',
  imports: [EffortAutocompleteComponent, ModelAutocompleteComponent, ModelEffortPopoverComponent],
  templateUrl: './case-settings.component.html',
  styleUrl: './case-settings.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  // Bubbles from the chip and the popover only: the textarea of the composer is outside this element.
  host: { '(focusout)': 'onFocusOut($event)' },
})
export class CaseSettingsComponent implements OnDestroy {
  protected readonly autocomplete = inject(ComposerAutocompleteService)
  protected readonly recentModels = inject(RecentModelsService)
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef)
  private readonly document = inject(DOCUMENT)
  private readonly zone = inject(NgZone)

  /** Unique per instance: a page may hold several composers (and so several of these). */
  private readonly idBase = `case-settings-${nextInstanceId++}`
  protected readonly modelIdPrefix = `${this.idBase}-model`
  protected readonly effortIdPrefix = `${this.idBase}-effort`
  protected readonly popoverIdPrefix = `${this.idBase}-popover`
  protected readonly popoverDialogId = `${this.popoverIdPrefix}-dialog`

  /** The model in use (an alias or an API model name); null when each agent uses its own. */
  readonly model = input<string | null>(null)

  /** The reasoning effort in use; null when each agent uses the effort of its model. */
  readonly effort = input<ReasoningEffort | null>(null)

  /** True when nothing can be changed now (case ended, case already created): the chip stays, inert. */
  readonly disabled = input(false)

  /** Why the chip is inert, shown as its tooltip while it is disabled; null keeps the usual tooltip. */
  readonly disabledHint = input<string | null>(null)

  /** What the server resolves for the agent that answers the next message; null while unknown. */
  readonly effective = input<EffectiveSettings | null>(null)

  /** The entry picked as the model; null model = back to each agent's own. */
  readonly modelSelected = output<ModelChoice>()

  /** The entry picked as the effort; null effort = back to each agent's model. */
  readonly effortSelected = output<EffortOption>()

  /** The pickers of the typed commands, for the host to drive from the textarea. */
  readonly modelPicker = viewChild(ModelAutocompleteComponent)
  readonly effortPicker = viewChild(EffortAutocompleteComponent)

  private readonly chip = viewChild<ElementRef<HTMLButtonElement>>('chip')

  // The inline pickers of the typed commands.
  protected readonly modelOpen = computed(() => this.autocomplete.modelSuggestions().length > 0)
  protected readonly effortOpen = computed(() => this.autocomplete.effortSuggestions().length > 0)
  protected readonly anyOpen = computed(() => this.modelOpen() || this.effortOpen())

  // The popover of the chip.
  protected readonly popoverOpen = signal(false)
  protected readonly popoverModels = signal<ModelChoice[]>([])

  /**
   * True when the model in use is known to take no reasoning effort (Anthropic, Gemini): the slider is inert. With
   * Default, the model the agent will run on says it.
   */
  protected readonly effortDisabled = computed(() => {
    const model = this.model()
    if (model === null) return this.effective()?.effortApplies === false
    return (
      this.popoverModels().find((choice) => choice.model !== null && sameModel(choice.model, model))
        ?.effortSupported === false
    )
  })

  /** Whatever dims the page on a phone: a popover or a picker. */
  protected readonly sheetOpen = computed(() => this.anyOpen() || this.popoverOpen())

  /**
   * The level the slider was moved to and that is waiting for its delay; undefined when there is none. It is what the
   * popover and the chip show meanwhile, so that the slider does not jump back before the save. Once saved, the
   * host's own value is shown again: it reflects the save at once, and the rollback if the save fails.
   */
  protected readonly pendingEffort = signal<ReasoningEffort | undefined>(undefined)
  protected readonly shownEffort = computed(() => this.pendingEffort() ?? this.effort())

  /**
   * The level the popover displays: the case's own (pending or stored) when set; otherwise the effective one the server
   * resolves, when it is known and the effort applies to the model; otherwise null. Display only: never saved.
   */
  protected readonly displayedEffort = computed<ReasoningEffort | null>(() => {
    const own = this.shownEffort()
    if (own !== null) return own
    const effective = this.effective()
    if (!effective || effective.effortApplies === false || this.effortDisabled()) return null
    return effective.reasoningEffort ?? null
  })

  protected readonly view = computed(() => chipView(this.model(), this.shownEffort(), this.effective()))

  protected readonly chipText = computed(() => chipText(this.view()))

  protected readonly chipTitle = computed(
    () => (this.disabled() ? this.disabledHint() : null) ?? this.view().title ?? DEFAULT_CHIP_TITLE
  )

  private effortTimer: ReturnType<typeof setTimeout> | null = null

  constructor() {
    const doc = this.document
    const onPointerDown = (event: Event) => this.onDocumentPointerDown(event)
    const onKeydown = (event: KeyboardEvent) => this.onDocumentKeydown(event)
    this.zone.runOutsideAngular(() => {
      doc.addEventListener('pointerdown', onPointerDown, true)
      doc.addEventListener('keydown', onKeydown, true)
    })
    inject(DestroyRef).onDestroy(() => {
      doc.removeEventListener('pointerdown', onPointerDown, true)
      doc.removeEventListener('keydown', onKeydown, true)
    })

    // A typed /model or /effort opens its inline picker: the popover gives way to it.
    effect(() => {
      if (this.anyOpen()) untracked(() => this.closePopover())
    })
  }

  // Runs before the output is destroyed (see [flushEffort]).
  ngOnDestroy(): void {
    this.flushEffort()
  }

  /** Opens the popover, or closes it when it is already open. */
  protected togglePopover(): void {
    if (this.popoverOpen()) {
      this.closePopover()
      return
    }
    this.openPopover()
  }

  /**
   * Opens the popover on its search field, unless nothing can be changed now: the chip is disabled, or the host says
   * neither the effort nor the model can be saved (the gate of the typed commands).
   */
  private openPopover(): void {
    if (this.disabled()) return
    if (!this.autocomplete.canChangeEffort() && !this.autocomplete.canChangeModel()) return
    // The popover replaces any picker of a typed command.
    this.autocomplete.modelSuggestions.set([])
    this.autocomplete.effortSuggestions.set([])
    // Read now, not reactively: the host's list may load late and is not a signal here.
    this.popoverModels.set(this.autocomplete.modelChoiceList())
    this.popoverOpen.set(true)
  }

  /** Closes the popover, saving the level still waiting for its delay. */
  protected closePopover(): void {
    if (!this.popoverOpen()) return
    this.flushEffort()
    this.popoverOpen.set(false)
  }

  /**
   * Keyboard on the chip. Closed: ArrowDown, Enter and Space open the popover (what Enter and Space would do as a
   * click, done on the keydown so that the focus can move at once). Open: the keys are the button's own. Escape is
   * handled for the whole document, see [onDocumentKeydown].
   */
  protected onChipKeydown(event: KeyboardEvent): void {
    if (event.ctrlKey || event.metaKey || this.popoverOpen() || !OPENING_KEYS.has(event.key)) return
    // Enter and Space would otherwise also click the chip, which would toggle the popover closed.
    event.preventDefault()
    this.openPopover()
  }

  /** A button clicks on the release of Space: the keydown already did the work, the click must not follow. */
  protected onChipKeyup(event: KeyboardEvent): void {
    if (event.key === ' ') event.preventDefault()
  }

  /**
   * A mousedown on the popover must not take the focus off what has it, except on its own controls: the slider and
   * the buttons are to be focused by the click, the padding and the borders are not.
   */
  protected onPopoverMousedown(event: MouseEvent): void {
    const target = event.target
    if (target instanceof Element && target.closest(FOCUSABLE)) return
    event.preventDefault()
  }

  /**
   * The focus left this component for something outside (Tab, a click elsewhere): the popover or the picker opened
   * from it goes with it. Not reached for a picker opened by the command, whose focus is in the textarea, outside.
   */
  protected onFocusOut(event: FocusEvent): void {
    if (!this.sheetOpen()) return
    const next = event.relatedTarget
    if (next instanceof Node && !this.host.nativeElement.contains(next)) this.closePickers()
  }

  /** A level picked on the slider (it is saved once the slider rests), or null for the reset (saved at once). */
  protected onPopoverEffort(level: ReasoningEffort | null): void {
    this.clearEffortTimer()
    if (level === null) {
      this.pendingEffort.set(undefined)
      this.effortSelected.emit(effortOption(null))
      return
    }
    this.pendingEffort.set(level)
    this.effortTimer = setTimeout(() => {
      this.effortTimer = null
      this.flushEffort()
    }, EFFORT_COMMIT_DELAY_MS)
  }

  /**
   * A model picked in the list; null = "Default", each agent's own. It is saved and remembered, the popover closes and
   * the focus goes back to the chip (taken first: the field that has it goes away with the popover).
   */
  protected onPopoverModel(model: string | null): void {
    const choice = this.popoverModels().find((candidate) => candidate.model === model)
    this.modelSelected.emit(choice ?? (model === null ? AGENT_MODEL_CHOICE : { model, label: model, description: '' }))
    this.recentModels.record(model)
    this.chip()?.nativeElement.focus()
    this.closePopover()
  }

  /**
   * Saves the level waiting for its delay, if it is a change. Also called when this component is destroyed, from
   * `ngOnDestroy`, which runs while the output still emits.
   */
  private flushEffort(): void {
    this.clearEffortTimer()
    const pending = this.pendingEffort()
    if (pending === undefined) return
    this.pendingEffort.set(undefined)
    if (pending !== this.effort()) this.effortSelected.emit(effortOption(pending))
  }

  private clearEffortTimer(): void {
    if (this.effortTimer === null) return
    clearTimeout(this.effortTimer)
    this.effortTimer = null
  }

  protected onModelPicked(choice: ModelChoice): void {
    this.modelSelected.emit(choice)
    this.recentModels.record(choice.model)
    this.restoreFocus()
  }

  protected onEffortPicked(option: EffortOption): void {
    this.effortSelected.emit(option)
    this.restoreFocus()
  }

  /**
   * The picker is gone: the focus must not fall to the body. It stays where it is when it is elsewhere (the
   * textarea of a picker opened by the command), and goes back to the chip when it was lost.
   */
  private restoreFocus(): void {
    const active = this.document.activeElement
    if (!active || active === this.document.body || this.host.nativeElement.contains(active)) {
      this.chip()?.nativeElement.focus()
    }
  }

  /** Closes the popover and both pickers, e.g. from the backdrop of the mobile sheet. */
  protected closePickers(): void {
    this.closeModelPicker()
    this.closeEffortPicker()
    this.closePopover()
  }

  /** A pointerdown outside the component dismisses the open popover or picker. */
  private onDocumentPointerDown(event: Event): void {
    if (!this.sheetOpen()) return
    const target = event.target
    if (target instanceof Node && this.host.nativeElement.contains(target)) return
    this.zone.run(() => this.closePickers())
  }

  /** Escape anywhere dismisses what is open, changes no model, and gives the focus back to the chip. */
  private onDocumentKeydown(event: KeyboardEvent): void {
    if (event.key !== 'Escape' || !this.sheetOpen()) return
    event.preventDefault()
    event.stopPropagation()
    const focusInside = this.host.nativeElement.contains(this.document.activeElement)
    this.zone.run(() => this.closePickers())
    if (focusInside) this.chip()?.nativeElement.focus()
  }

  protected closeModelPicker(): void {
    this.autocomplete.modelSuggestions.set([])
  }

  protected closeEffortPicker(): void {
    this.autocomplete.effortSuggestions.set([])
  }
}
