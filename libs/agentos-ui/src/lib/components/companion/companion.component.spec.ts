import { signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { CaseControllerService } from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { CompanionNavigationService } from '../../services/companion-navigation.service'
import { CaseGroup, CompanionStateService } from '../../services/companion-state.service'
import { ConfirmationDelegationApiService } from '../../services/confirmation-delegation-api.service'
import { CompanionComponent } from './companion.component'

describe('CompanionComponent', () => {
  let fixture: ComponentFixture<CompanionComponent>
  let groups: ReturnType<typeof signal<CaseGroup[]>>
  let removeNotification: jest.Mock
  let addMessageCase: jest.Mock
  let answerability: jest.Mock

  const group = (): CaseGroup => ({
    caseId: 'case-1',
    namespaceId: 'ns-1',
    caseTitle: 'Main Case',
    notifications: [
      {
        id: 'notification-q',
        caseId: 'sub-1',
        namespaceId: 'ns-1',
        kind: 'question',
        blocking: true,
        sourceEventId: 'question-event',
        agentName: 'Archay',
        question: 'Which branch?',
        options: ['main', 'dev'],
      },
      {
        id: 'notification-c',
        caseId: 'case-1',
        namespaceId: 'ns-1',
        kind: 'confirmation',
        blocking: true,
        sourceEventId: 'pending-event',
        toolName: 'FILES__remove',
        inputPreview: '{}',
      },
    ],
  })

  const element = (): HTMLElement => fixture.nativeElement as HTMLElement
  const buttonLabelled = (label: string): HTMLButtonElement =>
    Array.from(element().querySelectorAll('button')).find((b) => b.textContent?.trim() === label) as HTMLButtonElement

  beforeEach(() => {
    groups = signal<CaseGroup[]>([group()])
    removeNotification = jest.fn()
    addMessageCase = jest.fn(() => of(undefined))
    // Nothing known about who may answer by default: the buttons stay, as for an older server.
    answerability = jest.fn(() => throwError(() => new Error('not available')))
    TestBed.configureTestingModule({
      imports: [CompanionComponent],
      providers: [
        { provide: CompanionStateService, useValue: { groups, removeNotification, dismissGroup: jest.fn() } },
        { provide: CaseControllerService, useValue: { addMessageCase } },
        { provide: CompanionNavigationService, useValue: { navigateTo: jest.fn() } },
        { provide: ConfirmationDelegationApiService, useValue: { answerability } },
      ],
    })
    fixture = TestBed.createComponent(CompanionComponent)
    fixture.detectChanges()
  })

  afterEach(() => TestBed.resetTestingModule())

  it('words the cards with the shared presenter: a title and a detail for each', () => {
    const titles = Array.from(element().querySelectorAll('.companion__title')).map((t) => t.textContent?.trim())
    const details = Array.from(element().querySelectorAll('.companion__detail')).map((d) => d.textContent?.trim())

    expect(titles).toEqual(['Archay asks', 'Confirmation needed \u2014 FILES__remove'])
    expect(details).toEqual(['Which branch?', '{}'])
  })

  it('answers a question against the id of the question event, not the id of its notification', () => {
    buttonLabelled('dev').click()

    expect(addMessageCase).toHaveBeenCalledWith('sub-1', { content: 'dev', answerToEventId: 'question-event' })
    // The card goes at once, by the id of the notification.
    expect(removeNotification).toHaveBeenCalledWith('sub-1', 'notification-q')
  })

  it('approves and denies a confirmation against the id of the pending event, not the id of its notification', () => {
    buttonLabelled('Approve').click()
    buttonLabelled('Deny').click()

    expect(addMessageCase).toHaveBeenNthCalledWith(1, 'case-1', { content: 'yes', answerToEventId: 'pending-event' })
    expect(addMessageCase).toHaveBeenNthCalledWith(2, 'case-1', { content: 'no', answerToEventId: 'pending-event' })
    expect(removeNotification).toHaveBeenCalledWith('case-1', 'notification-c')
  })

  describe('who may answer a confirmation', () => {
    const answered = (result: object) => {
      answerability.mockReturnValue(of({ pendingEventId: 'pending-event', toolName: 'FILES__remove', ...result }))
      fixture.destroy()
      fixture = TestBed.createComponent(CompanionComponent)
      fixture.detectChanges()
      fixture.detectChanges()
    }

    it('asks the server about the confirmation of the card, once, by the id of the pending event', () => {
      expect(answerability).toHaveBeenCalledWith('case-1', 'pending-event')
      fixture.detectChanges()
      expect(answerability).toHaveBeenCalledTimes(1)
    })

    it('keeps Approve and Deny, and names whose run it is, for someone who may answer', () => {
      answered({ mayAnswer: true, principalDisplayName: 'Alice' })

      expect(buttonLabelled('Approve')).toBeTruthy()
      expect(buttonLabelled('Deny')).toBeTruthy()
      expect(element().textContent).toContain('Runs as Alice')
    })

    it('replaces Approve and Deny with the name of the user whose run it is, for someone who may not', () => {
      answered({ mayAnswer: false, principalDisplayName: 'Alice', reason: 'Confirmation delegation is DISALLOW' })

      expect(buttonLabelled('Approve')).toBeUndefined()
      expect(buttonLabelled('Deny')).toBeUndefined()
      expect(element().textContent).toContain('Only Alice can answer.')
    })

    it('keeps the buttons when the answer cannot be read: the server still refuses a wrong answer', () => {
      expect(buttonLabelled('Approve')).toBeTruthy()
    })
  })
})
