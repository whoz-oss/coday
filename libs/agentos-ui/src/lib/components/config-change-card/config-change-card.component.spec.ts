import { HttpErrorResponse } from '@angular/common/http'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ConfigChangeControllerService, ConfigChangeViewDto } from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { ConfigChangeCardComponent } from './config-change-card.component'

describe('ConfigChangeCardComponent', () => {
  let service: { viewConfigChange: jest.Mock; applyConfigChange: jest.Mock; rejectConfigChange: jest.Mock }
  let fixture: ComponentFixture<ConfigChangeCardComponent>

  const plan = (overrides: Partial<ConfigChangeViewDto> = {}): ConfigChangeViewDto =>
    ({
      questionId: 'q-1',
      caseId: 'case-1',
      recipientUserId: 'u-1',
      agentName: 'config',
      summary: 'Plug Acme',
      planHash: 'sha256:abc',
      createdAt: '2026-10-26T10:00:00Z',
      expiresAt: '2026-10-27T10:00:00Z',
      state: 'OPEN',
      canApply: true,
      warnings: [],
      operations: [
        {
          ref: 'key',
          order: 1,
          kind: 'AUTH_SETTING',
          action: 'CREATE',
          name: 'ACME_KEY',
          affects: 'CALLER_ONLY',
          value: { name: 'ACME_KEY', authType: 'API_KEY' },
          changes: [],
          secretInputs: [{ key: 'key./apiKey', path: '/apiKey', label: 'Acme API key' }],
          status: 'PENDING',
        },
        {
          ref: 'dev',
          order: 2,
          kind: 'AGENT',
          action: 'UPDATE',
          name: 'dev',
          affects: 'NAMESPACE_MEMBERS',
          changes: [{ path: '/instructions', before: 'old', after: 'new', remove: false }],
          secretInputs: [],
          status: 'PENDING',
        },
      ],
      ...overrides,
    }) as ConfigChangeViewDto

  function render(view: ConfigChangeViewDto): HTMLElement {
    service.viewConfigChange.mockReturnValue(of(view))
    fixture = TestBed.createComponent(ConfigChangeCardComponent)
    fixture.componentRef.setInput('caseId', 'case-1')
    fixture.componentRef.setInput('questionId', 'q-1')
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  function button(root: HTMLElement, label: string): HTMLButtonElement {
    const found = Array.from(root.querySelectorAll('button')).find((b) => b.textContent?.trim() === label)
    if (!found) throw new Error(`No button '${label}'`)
    return found as HTMLButtonElement
  }

  beforeEach(() => {
    service = { viewConfigChange: jest.fn(), applyConfigChange: jest.fn(), rejectConfigChange: jest.fn() }
    TestBed.configureTestingModule({
      imports: [ConfigChangeCardComponent],
      providers: [{ provide: ConfigChangeControllerService, useValue: service }],
    })
  })

  it('shows each operation with its diff and keeps Apply disabled until the secrets are typed', () => {
    const root = render(plan())

    expect(root.textContent).toContain('Create auth setting ACME_KEY')
    expect(root.textContent).toContain('/instructions')
    expect(button(root, 'Apply').disabled).toBe(true)

    const secret = root.querySelector('input[type="password"]') as HTMLInputElement
    secret.value = 's3cr3t'
    secret.dispatchEvent(new Event('input'))
    fixture.detectChanges()

    expect(button(root, 'Apply').disabled).toBe(false)
  })

  it('lists the fields of a created item in a dsDefinitionList', () => {
    const root = render(plan())

    const list = root.querySelector('dl.ds-dl')
    expect(list).not.toBeNull()
    expect(Array.from(list!.querySelectorAll('dt')).map((term) => term.textContent?.trim())).toEqual(
      expect.arrayContaining(['name', 'authType'])
    )
  })

  it('reads the AI kinds with their own labels and asks for the provider key as a secret', () => {
    const root = render(
      plan({
        operations: [
          {
            ref: 'prov',
            order: 1,
            kind: 'AI_PROVIDER',
            action: 'CREATE',
            name: 'acme-llm',
            affects: 'CALLER_ONLY',
            value: { name: 'acme-llm', apiType: 'OpenAI' },
            changes: [],
            secretInputs: [{ key: 'prov./apiKey', path: '/apiKey', label: 'Provider API key' }],
            status: 'PENDING',
          },
          {
            ref: 'model',
            order: 2,
            kind: 'AI_MODEL',
            action: 'CREATE',
            name: 'BIG',
            affects: 'CALLER_ONLY',
            value: { aiProviderId: { $op: 'prov' }, apiModelName: 'gpt-x', alias: 'BIG' },
            changes: [],
            secretInputs: [],
            status: 'PENDING',
          },
        ],
      } as Partial<ConfigChangeViewDto>)
    )

    expect(root.textContent).toContain('Create AI provider acme-llm')
    expect(root.textContent).toContain('Create AI model BIG')
    expect(root.textContent).toContain('id created by step 1 (acme-llm)')
    expect(button(root, 'Apply').disabled).toBe(true)
  })

  it('names the namespace the plan creates on the operations that go into it', () => {
    const root = render(
      plan({
        operations: [
          {
            ref: 'ns',
            order: 1,
            kind: 'NAMESPACE',
            action: 'CREATE',
            name: 'Copy',
            affects: 'PLATFORM',
            value: { name: 'Copy' },
            changes: [],
            secretInputs: [],
            status: 'PENDING',
          },
          {
            ref: 'sup',
            order: 2,
            kind: 'AGENT',
            action: 'CREATE',
            name: 'support',
            affects: 'NAMESPACE_MEMBERS',
            namespaceName: 'Copy',
            deployTo: 'NAMESPACE',
            value: { name: 'support' },
            changes: [],
            secretInputs: [],
            status: 'PENDING',
          },
        ],
      } as Partial<ConfigChangeViewDto>)
    )

    expect(root.textContent).toContain('Create namespace Copy')
    expect(root.textContent).toContain('Members of Copy')
    expect(root.textContent).toContain('Deployed on Copy so its members can use it.')
  })

  it('opens each step, lets the user fold it, and gathers the secrets next to Apply, saying why it is disabled', () => {
    const root = render(plan())

    const steps = Array.from(root.querySelectorAll('details'))
    expect(steps.length).toBe(2)
    expect(steps.every((step) => step.open)).toBe(true)
    expect(root.querySelector('fieldset')?.textContent).toContain('Acme API key')
    expect(root.textContent).toContain('Secret needed')
    expect(root.textContent).toContain('Type the Acme API key above to apply.')

    const secret = root.querySelector('fieldset input[type="password"]') as HTMLInputElement
    secret.value = 's3cr3t'
    secret.dispatchEvent(new Event('input'))
    fixture.detectChanges()

    expect(root.textContent).not.toContain('Type the Acme API key above to apply.')
    expect(root.textContent).not.toContain('Secret needed')
  })

  it('keeps a step collapsed by the user collapsed after a refresh of the view', () => {
    const root = render(plan())
    const summary = root.querySelector('details summary') as HTMLElement

    summary.click()
    fixture.detectChanges()
    expect((root.querySelector('details') as HTMLDetailsElement).open).toBe(false)
    ;(fixture.componentInstance as unknown as { load: () => void }).load()
    fixture.detectChanges()

    const steps = Array.from(root.querySelectorAll('details'))
    expect(steps[0].open).toBe(false)
    expect(steps[1].open).toBe(true)
  })

  describe('diff of an update', () => {
    const update = (change: Record<string, unknown>): ConfigChangeViewDto =>
      plan({
        operations: [
          {
            ref: 'dev',
            order: 1,
            kind: 'AGENT',
            action: 'UPDATE',
            name: 'dev',
            affects: 'NAMESPACE_MEMBERS',
            changes: [{ path: '/instructions', remove: false, ...change }],
            secretInputs: [],
            status: 'PENDING',
          },
        ],
      } as Partial<ConfigChangeViewDto>)

    const texts = (root: HTMLElement, selector: string): (string | undefined)[] =>
      Array.from(root.querySelectorAll(selector)).map(
        (el) => el.querySelector('.config-change__line-text')?.textContent
      )

    it('shows the old value as a removed line and the new one as an added line', () => {
      const root = render(update({ before: 'old', after: 'new' }))

      expect(texts(root, '.config-change__line--removed')).toEqual(['old'])
      expect(texts(root, '.config-change__line--added')).toEqual(['new'])
    })

    it('keeps the context around one changed line and collapses the rest', () => {
      const lines = (changed: string) =>
        Array.from({ length: 20 }, (_, i) => (i === 9 ? changed : `line ${i + 1}`)).join('\n')
      const root = render(update({ before: lines('old'), after: lines('new') }))

      expect(root.querySelectorAll('.config-change__line--context').length).toBe(6)
      const gaps = Array.from(root.querySelectorAll('.config-change__line--gap')).map((el) => el.textContent?.trim())
      expect(gaps).toEqual(['… 6 unchanged lines', '… 7 unchanged lines'])
    })

    it('shows a removal as removed lines only, with its badge', () => {
      const root = render(update({ before: 'a\nb', remove: true }))

      expect(texts(root, '.config-change__line--removed')).toEqual(['a', 'b'])
      expect(root.querySelector('.config-change__line--added')).toBeNull()
      expect(root.querySelector('.config-change__change .config-change__badge')?.textContent).toContain('removed')
    })

    it('shows a value with nothing before as added lines only', () => {
      const root = render(update({ after: 'a\nb' }))

      expect(texts(root, '.config-change__line--added')).toEqual(['a', 'b'])
      expect(root.querySelector('.config-change__line--removed')).toBeNull()
    })

    it('reads an integration before like its after', () => {
      const root = render(update({ path: '/integrations/jira', before: ['search', 'read'], after: [] }))

      expect(texts(root, '.config-change__line--removed')).toEqual(['only search, read'])
      expect(texts(root, '.config-change__line--added')).toEqual(['no tools'])
    })

    it('keeps the plain dash when there is nothing to compare', () => {
      const root = render(update({ remove: true }))

      expect(texts(root, '.config-change__line')).toEqual(['—'])
    })
  })

  it('shows a reference to another step as that step, not as JSON', () => {
    const root = render(
      plan({
        operations: [
          {
            ref: 'sup',
            order: 1,
            kind: 'AGENT',
            action: 'CREATE',
            name: 'support',
            affects: 'NAMESPACE_MEMBERS',
            deployTo: 'NAMESPACE',
            value: { name: 'support' },
            changes: [],
            secretInputs: [],
            status: 'PENDING',
          },
          {
            ref: 'p1',
            order: 2,
            kind: 'PROMPT',
            action: 'CREATE',
            name: 'triage',
            affects: 'NAMESPACE_MEMBERS',
            value: { name: 'triage', agentConfigId: { $op: 'sup' } },
            changes: [],
            secretInputs: [],
            status: 'PENDING',
          },
        ],
      } as Partial<ConfigChangeViewDto>)
    )

    expect(root.textContent).toContain('id created by step 1 (support)')
    expect(root.textContent).not.toContain('$op')
  })

  it('reads an integration given to an agent as the tools it grants, and long text as text', () => {
    const root = render(
      plan({
        operations: [
          {
            ref: 'dev',
            order: 1,
            kind: 'AGENT',
            action: 'UPDATE',
            name: 'dev',
            affects: 'NAMESPACE_MEMBERS',
            changes: [
              { path: '/integrations/google-drive', remove: false },
              { path: '/integrations/jira', after: ['search'], remove: false },
            ],
            secretInputs: [],
            status: 'PENDING',
          },
          {
            ref: 'acme',
            order: 2,
            kind: 'INTEGRATION',
            action: 'CREATE',
            name: 'acme',
            affects: 'NAMESPACE_MEMBERS',
            value: { name: 'acme', description: 'A long description '.repeat(10) },
            changes: [],
            secretInputs: [],
            status: 'PENDING',
          },
        ],
      } as Partial<ConfigChangeViewDto>)
    )

    expect(root.textContent).toContain('all tools')
    expect(root.textContent).toContain('only search')
    expect(root.querySelector('dd pre')).toBeNull()
  })

  it('says which integration a step copies', () => {
    const root = render(
      plan({
        operations: [
          {
            ref: 'copy',
            order: 1,
            kind: 'INTEGRATION',
            action: 'CREATE',
            name: 'github-api',
            affects: 'NAMESPACE_MEMBERS',
            namespaceName: 'agentos-forge',
            copyFrom: 'github-api',
            value: { name: 'github-api' },
            changes: [],
            secretInputs: [],
            status: 'PENDING',
          },
        ],
      } as Partial<ConfigChangeViewDto>)
    )

    expect(root.textContent).toContain('Copy of github-api')
    expect(root.textContent).toContain('Members of agentos-forge')
  })

  it('tells why a step was not applied once the plan is applied', () => {
    service.applyConfigChange.mockReturnValue(
      of({
        decision: 'FAILED',
        appliedBy: 'u-1',
        results: [{ ref: 'dev', status: 'DENIED', message: 'The user is not allowed to do this.' }],
      })
    )
    const root = render(plan({ operations: [plan().operations[1]] }))

    button(root, 'Apply').click()
    fixture.detectChanges()

    expect(root.textContent).toContain('Not allowed')
    expect(root.textContent).toContain('The user is not allowed to do this.')
    expect(root.textContent).toContain('Nothing was applied.')
  })

  it('empties the secret fields once applied, so what is shown matches what would be sent', () => {
    service.applyConfigChange.mockReturnValue(of({ decision: 'APPLIED', appliedBy: 'u-1', results: [] }))
    const root = render(plan())
    const secret = root.querySelector('input[type="password"]') as HTMLInputElement
    secret.value = 's3cr3t'
    secret.dispatchEvent(new Event('input'))
    fixture.detectChanges()

    button(root, 'Apply').click()
    fixture.detectChanges()

    expect((root.querySelector('input[type="password"]') as HTMLInputElement).value).toBe('')
  })

  it('offers to reject an expired plan, which still answers the agent', () => {
    service.rejectConfigChange.mockReturnValue(of(undefined))
    const root = render(plan({ state: 'EXPIRED', canApply: false, canReject: true } as Partial<ConfigChangeViewDto>))

    expect(root.textContent).toContain('This plan has expired')
    button(root, 'Reject').click()
    fixture.detectChanges()
    button(root, 'Reject the plan').click()

    expect(service.rejectConfigChange).toHaveBeenCalledWith('case-1', 'q-1', { comment: undefined })
  })

  it('applies the displayed plan with its hash and the typed secrets', () => {
    service.applyConfigChange.mockReturnValue(of({ decision: 'APPLIED', appliedBy: 'u-1', results: [] }))
    const root = render(plan())
    const secret = root.querySelector('input[type="password"]') as HTMLInputElement
    secret.value = 's3cr3t'
    secret.dispatchEvent(new Event('input'))
    fixture.detectChanges()

    button(root, 'Apply').click()

    expect(service.applyConfigChange).toHaveBeenCalledWith('case-1', 'q-1', {
      expectedPlanHash: 'sha256:abc',
      secrets: { 'key./apiKey': 's3cr3t' },
    })
  })

  it('keeps Apply and Reject disabled while the agent turn is still running', () => {
    service.viewConfigChange.mockReturnValue(of(plan({ operations: [plan().operations[1]] })))
    fixture = TestBed.createComponent(ConfigChangeCardComponent)
    fixture.componentRef.setInput('caseId', 'case-1')
    fixture.componentRef.setInput('questionId', 'q-1')
    fixture.componentRef.setInput('disabled', true)
    fixture.detectChanges()
    const root = fixture.nativeElement as HTMLElement

    expect(button(root, 'Apply').disabled).toBe(true)
    expect(button(root, 'Reject').disabled).toBe(true)
    expect(root.textContent).toContain('The agent is still working')
  })

  it('offers no action to a viewer the plan was not proposed to', () => {
    const root = render(plan({ canApply: false }))

    expect(root.querySelectorAll('button').length).toBe(0)
    expect(root.textContent).toContain('Only the person this plan was proposed to')
  })

  it('rejects with an optional comment', () => {
    service.rejectConfigChange.mockReturnValue(of(undefined))
    const root = render(plan())

    button(root, 'Reject').click()
    fixture.detectChanges()
    const comment = root.querySelector('textarea') as HTMLTextAreaElement
    comment.value = 'Not now'
    comment.dispatchEvent(new Event('input'))
    button(root, 'Reject the plan').click()

    expect(service.rejectConfigChange).toHaveBeenCalledWith('case-1', 'q-1', { comment: 'Not now' })
  })

  it('explains a conflict and reloads the plan', () => {
    service.applyConfigChange.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 409 })))
    const root = render(plan({ operations: [plan().operations[1]] }))

    button(root, 'Apply').click()
    fixture.detectChanges()

    expect(root.textContent).toContain('can no longer be applied as displayed')
    expect(service.viewConfigChange).toHaveBeenCalledTimes(2)
  })
})
