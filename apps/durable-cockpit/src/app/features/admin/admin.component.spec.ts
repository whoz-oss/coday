import { TestBed } from '@angular/core/testing'
import { provideRouter } from '@angular/router'
import { Observable, of, throwError } from 'rxjs'
import { DurableApiService } from '../../core/durable-api.service'
import { AdminSettingsView, AgentOption, DurableSettings, NamespaceOption } from '../../core/models'
import { AdminComponent, draftOf, trimmed } from './admin.component'

const SETTINGS: DurableSettings = {
  schedulerAgentConfigId: '',
  supervisorNamespaceId: '',
  supervisorAgent: 'Supervisor',
  defaultArchitectAgent: 'Architect',
  jiraIntegration: 'ATLASSIAN_JIRA',
  jiraSiteUrl: '',
  jiraIssueType: 'Bug',
  jiraMaxResults: 50,
  datadogIntegration: 'DATADOG',
  datadogDefaultSite: 'datadoghq.eu',
  githubIntegration: 'GITHUB',
  githubWebHosts: 'github.com',
  slackIntegration: 'SLACK',
  slackTool: 'postMessage',
  judgeIntegration: 'JEV',
  judgeOperation: 'askChat',
  judgeModel: 'typesafe/jev-1.14.0',
  judgeMaxCallsPerSweep: 60,
  factoryIntegration: 'FACTORY_WORKSTREAM',
  factoryAuthoringIntegration: 'FACTORY_AUTHORING',
  agentWorkflowTypes: 'bug-fix,accessibility-ticket',
  diagnosisMaxStartsPerSweep: 2,
  diagnosisMaxInFlight: 3,
  diagnosisMaxPerDay: 20,
  updatedAt: null,
}

function view(settings: DurableSettings = SETTINGS, localSteering = true): AdminSettingsView {
  return {
    settings,
    environment: {
      agentOsUrl: 'http://localhost:4005',
      factoryUrl: 'http://localhost:4006',
      localSteeringEnabled: localSteering,
      localOwner: localSteering ? 'ben@whoz.com' : null,
      persistenceMode: 'neo4j',
    },
  }
}

const NAMESPACES: NamespaceOption[] = [{ id: 'ns-1', name: 'Platform' }]
const AGENTS: AgentOption[] = [
  { id: 'agent-1', name: 'Durablay' },
  { id: 'agent-2', name: 'Architect' },
]

interface ApiMock {
  adminSettings: jest.Mock<Observable<AdminSettingsView>, []>
  updateAdminSettings: jest.Mock<Observable<AdminSettingsView>, [DurableSettings]>
  namespaces: jest.Mock<Observable<NamespaceOption[]>, []>
  agents: jest.Mock<Observable<AgentOption[]>, [string]>
}

function setup(initial: AdminSettingsView = view()) {
  const api: ApiMock = {
    adminSettings: jest.fn(() => of(initial)),
    updateAdminSettings: jest.fn((s: DurableSettings) => of(view({ ...s, updatedAt: '2026-11-01T10:00:00Z' }))),
    namespaces: jest.fn(() => of(NAMESPACES)),
    agents: jest.fn((_namespaceId: string) => of(AGENTS)),
  }
  TestBed.configureTestingModule({
    providers: [provideRouter([]), { provide: DurableApiService, useValue: api }],
  })
  const fixture = TestBed.createComponent(AdminComponent)
  fixture.detectChanges()
  const root = fixture.nativeElement as HTMLElement
  const control = <T extends HTMLElement>(id: string): T => {
    const el = root.querySelector<T>(`#${id}`)
    if (!el) throw new Error(`#${id} not found`)
    return el
  }
  const type = (el: HTMLInputElement | HTMLSelectElement, value: string): void => {
    el.value = value
    el.dispatchEvent(new Event(el instanceof HTMLSelectElement ? 'change' : 'input'))
    fixture.detectChanges()
  }
  const field = (formControlName: string): HTMLInputElement => {
    const el = root.querySelector<HTMLInputElement>(`[formControlName="${formControlName}"]`)
    if (!el) throw new Error(`${formControlName} not found`)
    return el
  }
  const saveButton = (): HTMLButtonElement => {
    const el = Array.from(root.querySelectorAll<HTMLButtonElement>('button')).find((b) =>
      b.textContent?.includes('Save settings')
    )
    if (!el) throw new Error('save button not found')
    return el
  }
  return { api, fixture, root, control, type, field, saveButton }
}

describe('admin settings helpers', () => {
  it('trims every text and leaves numbers alone', () => {
    const draft = trimmed(draftOf({ ...SETTINGS, jiraIntegration: '  JIRA_API ', jiraMaxResults: 25 }))
    expect(draft.jiraIntegration).toBe('JIRA_API')
    expect(draft.jiraMaxResults).toBe(25)
  })

  it('drops the timestamp of the service from what is edited', () => {
    expect('updatedAt' in draftOf({ ...SETTINGS, updatedAt: '2026-11-01T10:00:00Z' })).toBe(false)
  })
})

describe('AdminComponent', () => {
  afterEach(() => jest.useRealTimers())

  it('shows the read-only environment and the settings of the service', () => {
    const { root, field } = setup()
    const text = root.textContent ?? ''
    expect(text).toContain('http://localhost:4005')
    expect(text).toContain('http://localhost:4006')
    expect(text).toContain('Local steering (ben@whoz.com)')
    expect(field('jiraIntegration').value).toBe('ATLASSIAN_JIRA')
    expect(field('judgeMaxCallsPerSweep').value).toBe('60')
  })

  it('names the credentials security mode when local steering is off', () => {
    const { root } = setup(view(SETTINGS, false))
    expect(root.textContent).toContain('Credentials')
    expect(root.textContent).not.toContain('Local steering')
  })

  it('keeps Save disabled until something changed, then sends the trimmed settings and says so', () => {
    const { api, fixture, root, type, field, saveButton } = setup()
    expect(saveButton().disabled).toBe(true)

    type(field('jiraIntegration'), '  JIRA_API ')
    expect(saveButton().disabled).toBe(false)

    saveButton().click()
    fixture.detectChanges()

    expect(api.updateAdminSettings).toHaveBeenCalledTimes(1)
    expect(api.updateAdminSettings.mock.calls[0][0]).toMatchObject({ jiraIntegration: 'JIRA_API', jiraMaxResults: 50 })
    expect(root.querySelector('[role="status"]')?.textContent).toContain('Settings saved')
    expect(root.textContent).toContain('Last saved 2026-11-01T10:00')
    expect(saveButton().disabled).toBe(true)
  })

  it('refuses a quota below 1 before calling the service', () => {
    const { api, fixture, root, type, field, saveButton } = setup()
    type(field('diagnosisMaxPerDay'), '0')
    expect(saveButton().disabled).toBe(true)
    expect(root.querySelector('small.bad')?.textContent).toContain('Diagnosis max per day')

    fixture.componentInstance['save']()
    expect(api.updateAdminSettings).not.toHaveBeenCalled()
  })

  it('shows the refusal of the service as an alert and keeps the edits', () => {
    const { api, fixture, root, type, field, saveButton } = setup()
    api.updateAdminSettings.mockReturnValue(throwError(() => new Error('jiraSiteUrl must be an http(s) URL')))
    type(field('jiraSiteUrl'), 'whoz.atlassian.net')
    saveButton().click()
    fixture.detectChanges()

    expect(root.querySelector('.savebar [role="alert"]')?.textContent).toContain('jiraSiteUrl must be an http(s) URL')
    expect(field('jiraSiteUrl').value).toBe('whoz.atlassian.net')
    expect(root.querySelector('[role="status"]')).toBeNull()
  })

  it('reports a failed reload and keeps what the form showed', () => {
    const { api, fixture, root } = setup()
    api.adminSettings.mockReturnValue(throwError(() => new Error('boom')))
    fixture.componentInstance['load']()
    fixture.detectChanges()
    // The form of the first successful load stays; a reload failure is reported on top of it.
    expect(root.querySelector('[role="alert"]')?.textContent).toContain('boom')
    expect(root.querySelector('form')).not.toBeNull()
  })

  it('lists the agents of the supervisor namespace and stores the id of the scheduler, the names of the others', () => {
    jest.useFakeTimers()
    const { api, fixture, root, control, type, saveButton } = setup()
    expect(root.querySelector('#admin-scheduler')?.tagName).toBe('INPUT')

    type(control<HTMLSelectElement>('admin-namespace'), 'ns-1')
    jest.advanceTimersByTime(300)
    fixture.detectChanges()
    expect(api.agents).toHaveBeenCalledWith('ns-1')
    expect(root.querySelector('#admin-scheduler')?.tagName).toBe('SELECT')

    type(control<HTMLSelectElement>('admin-scheduler'), 'agent-1')
    type(control<HTMLSelectElement>('admin-supervisor'), 'Durablay')
    saveButton().click()
    fixture.detectChanges()

    expect(api.updateAdminSettings.mock.calls[0][0]).toMatchObject({
      supervisorNamespaceId: 'ns-1',
      schedulerAgentConfigId: 'agent-1',
      supervisorAgent: 'Durablay',
    })
  })

  it('falls back on text inputs when AgentOS lists no namespace', () => {
    const { api, root } = setup()
    expect(api.namespaces).toHaveBeenCalled()
    api.namespaces.mockReturnValue(of([]))
    const second = TestBed.createComponent(AdminComponent)
    second.detectChanges()
    expect((second.nativeElement as HTMLElement).querySelector('#admin-namespace')?.tagName).toBe('INPUT')
    expect(root.querySelector('#admin-namespace')?.tagName).toBe('SELECT')
  })
})
