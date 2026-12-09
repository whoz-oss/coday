import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { MatIcon } from '@angular/material/icon'
import { MatMenuModule } from '@angular/material/menu'
import { ComposerRecipient, RecipientChoice, TeamReason } from '../case-chat/composer-recipient'

/** One line of the menu of the pill: somebody the next messages can be sent to. */
export interface RecipientOption {
  /** Unique key of the line. */
  key: string
  label: string
  icon: 'smart_toy' | 'group'
  /** What is chosen when the line is clicked. */
  choice: RecipientChoice
  /** The line that holds now. */
  selected: boolean
}

/** Why a message goes to the team, as a tooltip. */
const TEAM_TITLES: Record<TeamReason, string> = {
  locked: '',
  off: '/off: this message goes to the team only',
  running: 'An agent is working: this message goes to the team, the agent will read it on its next turn',
  member: 'This message goes to the team, the person you mention is notified',
  'unknown-mention': 'Nobody of this case has this name: the message goes to the team',
  'team-only': 'Team only: no agent answers until you choose one',
  'no-agent': 'No agent to answer: the message goes to the team. Mention one with @ to get a reply',
}

/**
 * RecipientPillComponent — says who receives the message being typed in the composer of a shared case, and lets the
 * user choose: an agent (`@Name`) or the team only.
 *
 * Purely presentational: the recipient and the lines of the menu come in, the choice goes out. Locked (a guest, a
 * member who cannot address agents), the pill only tells and offers no menu.
 */
@Component({
  selector: 'agentos-recipient-pill',
  imports: [MatIcon, MatMenuModule],
  templateUrl: './recipient-pill.component.html',
  styleUrl: './recipient-pill.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class RecipientPillComponent {
  readonly recipient = input.required<ComposerRecipient>()
  readonly options = input<RecipientOption[]>([])
  readonly locked = input(false)
  /** The tooltip of a locked pill: why the user cannot address an agent. */
  readonly lockedReason = input<string | null>(null)

  /** The user picked a line of the menu. */
  readonly chosen = output<RecipientChoice>()

  /** The agent the message goes to, null when it goes to the team. */
  protected readonly agentName = computed(() => {
    const recipient = this.recipient()
    return recipient.kind === 'agent' || recipient.kind === 'command' ? recipient.agentName : null
  })

  protected readonly icon = computed(() => (this.agentName() ? 'smart_toy' : 'group'))

  protected readonly label = computed(() => (this.agentName() ? `@${this.agentName()}` : 'Team'))

  protected readonly ariaLabel = computed(() =>
    this.agentName() ? `Recipient: @${this.agentName()}` : 'Recipient: the team'
  )

  protected readonly title = computed(() => {
    const recipient = this.recipient()
    if (this.locked()) return this.lockedReason() ?? TEAM_TITLES['locked']
    if (recipient.kind === 'team') return TEAM_TITLES[recipient.reason] || 'This message goes to the team'
    if (recipient.kind === 'command') return 'A /prompt command: the server runs it'
    return `This message goes to @${this.agentName()}. Click to choose another recipient`
  })
}
