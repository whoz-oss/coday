import { ChangeDetectionStrategy, Component, computed, effect, input, output, signal, viewChild } from '@angular/core'
import { AgentConfig } from '@whoz-oss/agentos-api-client'
import {
  AvatarStackComponent,
  OptionContentDirective,
  OptionListComponent,
  OptionListItem,
} from '@whoz-oss/design-system'
import {
  EVERYONE_MENTION,
  EveryoneMention,
  everyoneAriaLabel,
  MemberMention,
} from '../composer-autocomplete/member-mention'

/** What a row of the list stands for. */
type Mention = { kind: 'agent'; agent: AgentConfig } | { kind: 'member'; member: MemberMention } | { kind: 'everyone' }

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
 * The list itself is a `ds-option-list` (not focusable: the textarea keeps the focus), so that the keyboard, the ids and
 * the look are the ones of every listbox. No option is `aria-selected`: nothing is chosen yet, the active row is the
 * highlighted one.
 *
 * The component is purely presentational: no HTTP calls, no state management.
 */
@Component({
  selector: 'agentos-agent-autocomplete',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [AvatarStackComponent, OptionListComponent, OptionContentDirective],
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

  /** Emits when the user presses Escape — parent should close the dropdown. */
  readonly dismissed = output<void>()

  /** True when agents and people are listed together, so that each group gets its heading. */
  private readonly grouped = computed(() => this.members().length > 0 || this.everyone() !== null)

  /** Accessible name of the `@all` row: who it notifies. */
  private readonly everyoneLabel = computed(() => {
    const everyone = this.everyone()
    return everyone ? everyoneAriaLabel(everyone.people) : ''
  })

  /** The rows, in keyboard order: the agents, the `@all` row, then the people. */
  protected readonly rows = computed<OptionListItem<Mention>[]>(() => {
    const grouped = this.grouped()
    const rows: OptionListItem<Mention>[] = this.agents().map(
      (agent): OptionListItem<Mention> => ({
        value: { kind: 'agent', agent },
        label: '@' + agent.name,
        description: agent.description || undefined,
        group: grouped ? 'Agents' : undefined,
      })
    )
    if (this.everyone()) {
      rows.push({
        value: { kind: 'everyone' },
        label: '@all',
        group: 'People',
        ariaLabel: this.everyoneLabel(),
      })
    }
    for (const member of this.members()) {
      rows.push({
        value: { kind: 'member', member },
        label: '@' + member.handle,
        description: member.label + (member.email && member.email !== member.label ? ' · ' + member.email : ''),
        group: 'People',
      })
    }
    return rows
  })

  protected readonly activeIndex = signal<number | null>(0)

  private readonly list = viewChild.required<OptionListComponent<Mention>>(OptionListComponent)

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
    if (key === 'Escape') this.dismissed.emit()
    else this.list().navigate(key)
  }

  protected onPicked(mention: Mention): void {
    switch (mention.kind) {
      case 'agent':
        this.selected.emit(mention.agent)
        break
      case 'member':
        this.memberSelected.emit(mention.member)
        break
      case 'everyone':
        this.memberSelected.emit(EVERYONE_MENTION)
        break
    }
  }

  /**
   * Builds the completion text inserted into the textarea on selection.
   * Always `@{name} ` with a trailing space.
   */
  completionFor(agent: AgentConfig): string {
    return `@${agent.name} `
  }
}
