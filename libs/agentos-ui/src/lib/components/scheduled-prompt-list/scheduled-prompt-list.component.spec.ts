import { HttpErrorResponse } from '@angular/common/http'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import { ScheduledPrompt, SchedulerEndType, SchedulerUnit } from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { ScheduledPromptStateService } from '../../services/scheduled-prompt-state.service'
import { ScheduledPromptListComponent } from './scheduled-prompt-list.component'

/**
 * "Run now" and "Next run" of the namespace scheduled prompt list. All the state is prepared before the first
 * detectChanges: the component is OnPush.
 */
describe('ScheduledPromptListComponent', () => {
  let fixture: ComponentFixture<ScheduledPromptListComponent>

  const state = {
    listPlatform: jest.fn(),
    listByNamespace: jest.fn(),
    runNow: jest.fn(),
    enable: jest.fn(),
    disable: jest.fn(),
    delete: jest.fn(),
  }

  const prompt = (overrides: Partial<ScheduledPrompt>): ScheduledPrompt => ({
    id: 'sp-1',
    namespaceId: 'ns-1',
    name: 'Nightly',
    agentConfigId: 'agent-1',
    promptContent: 'Hello',
    recurrence: { unit: SchedulerUnit.MINUTE, days: [], interval: 15, timeUtc: '09:00' },
    planning: { startDate: '2026-12-02', endType: SchedulerEndType.NEVER },
    enabled: true,
    worktree: false,
    targetUserIds: [],
    removed: false,
    nextRunAt: '2026-12-02T14:30:00Z',
    ...overrides,
  })

  const root = () => fixture.nativeElement as HTMLElement
  const runNowButton = (): HTMLButtonElement | undefined =>
    Array.from(root().querySelectorAll('button')).find((b) => b.textContent?.trim() === 'Run now')

  function setup(platform: ScheduledPrompt[], namespace: ScheduledPrompt[]): void {
    state.listPlatform.mockReturnValue(of(platform))
    state.listByNamespace.mockReturnValue(of(namespace))
    TestBed.configureTestingModule({
      imports: [ScheduledPromptListComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { snapshot: { params: { namespaceId: 'ns-1' } } } },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: ScheduledPromptStateService, useValue: state },
      ],
    })
    fixture = TestBed.createComponent(ScheduledPromptListComponent)
  }

  beforeEach(() => {
    Object.values(state).forEach((fn) => fn.mockReset())
  })

  it('shows the schedule of a fixed-period prompt and its next run in local time with UTC', () => {
    setup([], [prompt({})])
    fixture.detectChanges()

    const text = root().textContent ?? ''
    expect(text).toContain('Every 15 minutes')
    expect(text).toContain('Next run')
    expect(text).toContain('14:30 UTC')
  })

  it('shows a dash instead of the next run of a disabled prompt', () => {
    setup([], [prompt({ enabled: false })])
    fixture.detectChanges()

    expect(root().textContent).not.toContain('14:30 UTC')
    expect(root().querySelector('td[data-label="Next run"]')?.textContent?.trim()).toBe('—')
  })

  it('starts a run and shows a status line', () => {
    state.runNow.mockReturnValue(of({ id: 'run-1', status: 'RUNNING', trigger: 'MANUAL' }))
    setup([], [prompt({})])
    fixture.detectChanges()

    runNowButton()?.click()
    fixture.detectChanges()

    expect(state.runNow).toHaveBeenCalledWith('sp-1')
    const status = root().querySelector('ds-notice[role="status"]')
    expect(status?.textContent).toContain('Run started for "Nightly"')
    expect(root().querySelector('ds-notice[role="alert"]')).toBeNull()
  })

  it('shows the message of the server when the run is refused', () => {
    state.runNow.mockReturnValue(
      throwError(
        () =>
          new HttpErrorResponse({
            status: 409,
            error: { message: 'A run of this scheduled prompt is already in progress' },
          })
      )
    )
    setup([], [prompt({})])
    fixture.detectChanges()

    runNowButton()?.click()
    fixture.detectChanges()

    expect(root().querySelector('ds-notice[role="alert"]')?.textContent).toContain('already in progress')
  })

  it('falls back to a generic message when the server gives none', () => {
    state.runNow.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 500 })))
    setup([], [prompt({})])
    fixture.detectChanges()

    runNowButton()?.click()
    fixture.detectChanges()

    expect(root().querySelector('ds-notice[role="alert"]')?.textContent).toContain('Starting "Nightly" failed')
  })

  it('does not offer Run now on an inherited platform prompt', () => {
    setup([prompt({ id: 'sp-platform', namespaceId: null, name: 'Platform' })], [])
    fixture.detectChanges()

    expect(runNowButton()).toBeUndefined()
    expect(root().textContent).toContain('Inherited')
  })
})
