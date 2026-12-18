import {
  ChangeDetectionStrategy,
  Component,
  computed,
  effect,
  ElementRef,
  input,
  output,
  signal,
  viewChildren,
} from '@angular/core'
import { AgentConfig } from '@whoz-oss/agentos-api-client'
import { AvatarStackComponent } from '@whoz-oss/design-system'
import {
  EVERYONE_MENTION,
  EveryoneMention,
  everyoneAriaLabel,
  MemberMention,
} from '../composer-autocomplete/member-mention'

/**
 * AgentAutocompleteComponent — presentational @-mention suggestion dropdown.
 *
 * Receives the filtered list of agent configs to display and emits the selected one. A host in a shared case also
 * passes the people it can mention: they are listed after the agents, in the same keyboard order, and selecting one
 * emits `memberSelected` (a person is mentioned, never called like an agent). When there are people, the two kinds
 * are shown as two groups under an "Agents" and a "People" heading; the headings are not options, so they take no
 * part in the keyboard navigation. Without people the list has no heading.
 * A host can also pass `everyone` (the `@all` mention): it is the first option of the People group, before the
 * people, and selecting it emits `memberSelected` with `EVERYONE_MENTION`.
 * Keyboard navigation (ArrowUp/Down/Enter/Escape) is delegated from the parent
 * via the `navigate(key)` method — the parent owns the textarea and intercepts keydown.
 *
 * The component is purely presentational: no HTTP calls, no state management.
 */
@Component({
  selector: 'agentos-agent-autocomplete',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [AvatarStackComponent],
  templateUrl: './agent-autocomplete.component.html',
  styleUrl: './agent-autocomplete.component.scss',
})
export class AgentAutocompleteComponent {
  /** Filtered list of agent configs to display. */
  readonly agents = input.required<AgentConfig[]>()

  /** The people of the case matching what is typed, listed after the agents. Empty outside a shared case. */
  readonly members = input<MemberMention[]>([])

  /**
   * Everyone `@all` would notify, when the row is offered: it heads the People group. Null = no `@all` row. It is not
   * a member of `members`: the host gives the people, this component only lays the row out.
   */
  readonly everyone = input<EveryoneMention | null>(null)

  /** Emits the agent config chosen by the user (click or Enter). */
  readonly selected = output<AgentConfig>()

  /** Emits the person chosen by the user (click or Enter). */
  readonly memberSelected = output<MemberMention>()

  /** True when agents and people are listed together, so that each group gets its heading. */
  protected readonly grouped = computed(() => this.members().length > 0 || this.everyone() !== null)

  /** The `@all` row sits between the agents and the people: it shifts the people by one place. */
  private readonly everyoneOffset = computed(() => (this.everyone() ? 1 : 0))

  /** Accessible name of the `@all` row: who it notifies. */
  protected readonly everyoneLabel = computed(() => {
    const everyone = this.everyone()
    return everyone ? everyoneAriaLabel(everyone.people) : ''
  })

  /** Emits when the user presses Escape — parent should close the dropdown. */
  readonly dismissed = output<void>()

  protected readonly activeIndex = signal(0)

  private readonly itemRefs = viewChildren<ElementRef<HTMLLIElement>>('agentItem')

  constructor() {
    // Reset selection index whenever the list changes.
    effect(() => {
      this.agents()
      this.members()
      this.everyone()
      this.activeIndex.set(0)
    })
  }

  /**
   * Handle keyboard navigation delegated from the parent composer.
   * @param key ArrowUp | ArrowDown | Enter | Escape
   */
  navigate(key: 'ArrowUp' | 'ArrowDown' | 'Enter' | 'Escape'): void {
    const count = this.agents().length + this.everyoneOffset() + this.members().length
    switch (key) {
      case 'ArrowDown':
        this.activeIndex.set(Math.min(this.activeIndex() + 1, count - 1))
        this.scrollActiveIntoView()
        break
      case 'ArrowUp':
        this.activeIndex.set(Math.max(this.activeIndex() - 1, 0))
        this.scrollActiveIntoView()
        break
      case 'Enter': {
        const index = this.activeIndex()
        const agent = this.agents()[index]
        if (agent) {
          this.selected.emit(agent)
          break
        }
        const member = this.members()[index - this.agents().length - this.everyoneOffset()]
        if (member) {
          this.memberSelected.emit(member)
        } else if (this.everyone() && index === this.agents().length) {
          this.memberSelected.emit(EVERYONE_MENTION)
        }
        break
      }
      case 'Escape':
        this.dismissed.emit()
        break
    }
  }

  protected onItemClick(agent: AgentConfig): void {
    this.selected.emit(agent)
  }

  protected onMemberClick(member: MemberMention): void {
    this.memberSelected.emit(member)
  }

  protected onEveryoneClick(): void {
    this.memberSelected.emit(EVERYONE_MENTION)
  }

  protected isActive(index: number): boolean {
    return this.activeIndex() === index
  }

  /** The `@all` row comes right after the agents in the keyboard order. */
  protected isEveryoneActive(): boolean {
    return this.activeIndex() === this.agents().length
  }

  /** The members come after the agents, and after the `@all` row when there is one, in the keyboard order. */
  protected isMemberActive(index: number): boolean {
    return this.activeIndex() === this.memberIndex(index)
  }

  /** Keyboard index of the member at [index] of the people. */
  protected memberIndex(index: number): number {
    return this.agents().length + this.everyoneOffset() + index
  }

  /**
   * Builds the completion text inserted into the textarea on selection.
   * Always `@{name} ` with a trailing space.
   */
  completionFor(agent: AgentConfig): string {
    return `@${agent.name} `
  }

  private scrollActiveIntoView(): void {
    this.itemRefs()[this.activeIndex()]?.nativeElement.scrollIntoView({ block: 'nearest' })
  }
}
