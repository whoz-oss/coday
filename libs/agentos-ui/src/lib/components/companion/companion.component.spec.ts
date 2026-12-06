import { signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { CaseControllerService } from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { CompanionNavigationService } from '../../services/companion-navigation.service'
import { CaseGroup, CompanionStateService } from '../../services/companion-state.service'
import { CompanionComponent } from './companion.component'

describe('CompanionComponent', () => {
  let fixture: ComponentFixture<CompanionComponent>
  let groups: ReturnType<typeof signal<CaseGroup[]>>
  let removeNotification: jest.Mock
  let addMessageCase: jest.Mock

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
    TestBed.configureTestingModule({
      imports: [CompanionComponent],
      providers: [
        { provide: CompanionStateService, useValue: { groups, removeNotification, dismissGroup: jest.fn() } },
        { provide: CaseControllerService, useValue: { addMessageCase } },
        { provide: CompanionNavigationService, useValue: { navigateTo: jest.fn() } },
      ],
    })
    fixture = TestBed.createComponent(CompanionComponent)
    fixture.detectChanges()
  })

  afterEach(() => TestBed.resetTestingModule())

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
})
