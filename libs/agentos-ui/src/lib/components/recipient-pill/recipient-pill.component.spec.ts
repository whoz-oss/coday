import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ComposerRecipient, RecipientChoice } from '../case-chat/composer-recipient'
import { RecipientOption, RecipientPillComponent } from './recipient-pill.component'

const OPTIONS: RecipientOption[] = [
  { key: 'auto', label: '@Archay · last turn', icon: 'smart_toy', choice: { kind: 'auto' }, selected: true },
  {
    key: 'agent:Coday',
    label: '@Coday',
    icon: 'smart_toy',
    choice: { kind: 'agent', agentName: 'Coday' },
    selected: false,
  },
  { key: 'team', label: 'Team only', icon: 'group', choice: { kind: 'team' }, selected: false },
]

describe('RecipientPillComponent', () => {
  let fixture: ComponentFixture<RecipientPillComponent>
  let chosen: RecipientChoice[]

  function render(
    recipient: ComposerRecipient,
    inputs: { locked?: boolean; lockedReason?: string | null; options?: RecipientOption[] } = {}
  ): void {
    fixture = TestBed.createComponent(RecipientPillComponent)
    fixture.componentRef.setInput('recipient', recipient)
    fixture.componentRef.setInput('options', inputs.options ?? OPTIONS)
    fixture.componentRef.setInput('locked', inputs.locked ?? false)
    fixture.componentRef.setInput('lockedReason', inputs.lockedReason ?? null)
    chosen = []
    fixture.componentInstance.chosen.subscribe((choice) => chosen.push(choice))
    fixture.detectChanges()
  }

  const pill = (): HTMLButtonElement =>
    (fixture.nativeElement as HTMLElement).querySelector<HTMLButtonElement>('.recipient-pill')!
  const icon = (): string => pill().querySelector('.recipient-pill__icon')!.textContent!.trim()
  const label = (): string => pill().querySelector('.recipient-pill__label')!.textContent!.trim()

  beforeEach(() => TestBed.configureTestingModule({ imports: [RecipientPillComponent] }))
  afterEach(() => TestBed.resetTestingModule())

  it('shows the agent with the robot icon', () => {
    render({ kind: 'agent', agentName: 'Archay', source: 'last' })
    expect(icon()).toBe('smart_toy')
    expect(label()).toBe('@Archay')
    expect(pill().getAttribute('aria-label')).toBe('Recipient: @Archay')
    expect(pill().classList).not.toContain('recipient-pill--team')
  })

  it('shows the agent of a /prompt command, and the team when it has none', () => {
    render({ kind: 'command', agentName: 'Archay' })
    expect(label()).toBe('@Archay')
    render({ kind: 'command', agentName: null })
    expect(label()).toBe('Team')
  })

  it('shows the team with the group icon, and says why in its tooltip', () => {
    render({ kind: 'team', reason: 'running' })
    expect(icon()).toBe('group')
    expect(label()).toBe('Team')
    expect(pill().getAttribute('aria-label')).toBe('Recipient: the team')
    expect(pill().classList).toContain('recipient-pill--team')
    expect(pill().title).toContain('An agent is working')
  })

  it('truncates a long name with an ellipsis, not with a wrap', () => {
    render({ kind: 'agent', agentName: 'AnAgentWithAVeryLongNameIndeed', source: 'mention' })
    expect(pill().querySelector('.recipient-pill__label')).not.toBeNull()
    expect(label()).toBe('@AnAgentWithAVeryLongNameIndeed')
  })

  it('is disabled when locked, with the reason as tooltip', () => {
    render({ kind: 'team', reason: 'locked' }, { locked: true, lockedReason: 'As a guest, you only talk to the team' })
    expect(pill().disabled).toBe(true)
    expect(pill().title).toBe('As a guest, you only talk to the team')
  })

  it('opens a menu whose selected line is marked, and emits the choice of the clicked line', () => {
    render({ kind: 'agent', agentName: 'Archay', source: 'last' })
    pill().click()
    fixture.detectChanges()
    const items = Array.from(document.querySelectorAll<HTMLElement>('[role="menuitemradio"]'))
    expect(items).toHaveLength(3)
    expect(items[0].textContent).toContain('@Archay · last turn')
    expect(items[1].textContent).toContain('@Coday')
    expect(items[2].textContent).toContain('Team only')
    expect(items.map((item) => item.getAttribute('aria-checked'))).toEqual(['true', 'false', 'false'])
    items[2].click()
    expect(chosen).toEqual([{ kind: 'team' }])
  })
})
