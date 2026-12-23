import { ComponentFixture, TestBed } from '@angular/core/testing'
import { MatDialog } from '@angular/material/dialog'
import { provideNoopAnimations } from '@angular/platform-browser/animations'
import { Observable, of, throwError } from 'rxjs'
import { FactoryApiError, FactoryApiService, GitHubKey, GitHubKeysOverview } from '../../../core/factory-api.service'
import { ConfirmDialogComponent, ConfirmDialogData } from '../confirm-dialog.component'
import { GitHubKeysPanelComponent } from './github-keys-panel.component'

function key(overrides: Partial<GitHubKey> = {}): GitHubKey {
  return {
    keyId: 'k1',
    name: 'Team A',
    configured: true,
    maskedToken: 'ghp_…6789',
    status: 'connected',
    login: 'octocat',
    workstreamIds: ['ws-1', 'ws-2'],
    createdAt: '2026-01-01T00:00:00Z',
    updatedAt: '2026-01-01T00:00:00Z',
    ...overrides,
  }
}

const overview: GitHubKeysOverview = {
  keys: [key(), key({ keyId: 'k2', name: 'Team B', maskedToken: '****', login: null, workstreamIds: ['ws-3'] })],
  workstreams: [
    { workstreamId: 'ws-1', name: 'One', status: 'active', githubKeyId: 'k1' },
    { workstreamId: 'ws-2', name: 'Two', status: 'paused', githubKeyId: 'k1' },
    { workstreamId: 'ws-3', name: 'Three', status: 'active', githubKeyId: 'k2' },
    { workstreamId: 'ws-4', name: 'Four', status: 'active', githubKeyId: null },
    { workstreamId: 'ws-5', name: 'Old', status: 'archived', githubKeyId: null },
  ],
}

const empty: GitHubKeysOverview = { keys: [], workstreams: [] }

/** Existing workstreams still carry the `Namespace <uuid>` name the first run gave them. */
const NS_PAYMENTS = 'aaaaaaaa-0000-4000-8000-000000000001'
const NS_BILLING = 'bbbbbbbb-0000-4000-8000-000000000002'
const NS_FRESH = 'cccccccc-0000-4000-8000-000000000003'
const NS_LEGACY = 'dddddddd-0000-4000-8000-000000000004'

const namedOverview: GitHubKeysOverview = {
  keys: [
    key({ workstreamIds: ['ws-pay'] }),
    key({ keyId: 'k2', name: 'Team B', maskedToken: '****', login: null, workstreamIds: [] }),
  ],
  workstreams: [
    {
      workstreamId: 'ws-pay',
      name: `Namespace ${NS_PAYMENTS}`,
      namespaceId: NS_PAYMENTS,
      status: 'active',
      githubKeyId: 'k1',
    },
    {
      workstreamId: 'ws-bil',
      name: `Namespace ${NS_BILLING}`,
      namespaceId: NS_BILLING,
      status: 'active',
      githubKeyId: null,
    },
  ],
}

/** `NS_FRESH` never had a run: it has no workstream. */
const catalog = [
  { id: NS_PAYMENTS, name: 'Payments' },
  { id: NS_BILLING, name: 'Billing' },
  { id: NS_FRESH, name: 'Fresh project' },
]

interface ApiStub {
  getGitHubKeys: jest.Mock
  getNamespaces: jest.Mock
  createGitHubKey: jest.Mock
  updateGitHubKey: jest.Mock
  assignGitHubKeyWorkstreams: jest.Mock
  deleteGitHubKey: jest.Mock
  testGitHubKey: jest.Mock
}

function createApi(overrides: Partial<ApiStub> = {}): ApiStub {
  return {
    getGitHubKeys: jest.fn().mockReturnValue(of(overview)),
    getNamespaces: jest.fn().mockReturnValue(of([])),
    createGitHubKey: jest.fn().mockReturnValue(of(key({ keyId: 'k3', name: 'New', workstreamIds: [] }))),
    updateGitHubKey: jest.fn().mockReturnValue(of(key())),
    assignGitHubKeyWorkstreams: jest
      .fn()
      .mockReturnValue(of({ key: key(), workstreams: [], unassignedWorkstreamIds: [], transferredWorkstreamIds: [] })),
    deleteGitHubKey: jest.fn().mockReturnValue(of({ deletedKeyId: 'k1', unassignedWorkstreamIds: ['ws-1', 'ws-2'] })),
    testGitHubKey: jest.fn().mockReturnValue(of(key())),
    ...overrides,
  }
}

function apiError(code: string, message: string, status: number, details?: Record<string, unknown>): FactoryApiError {
  return { code, message, status, ...(details ? { details } : {}), raw: null }
}

type DialogResult = { afterClosed: () => Observable<boolean | undefined> }

interface DialogStub {
  open: jest.Mock<DialogResult, [unknown, { data: ConfirmDialogData }]>
}

function createDialog(...answers: Array<boolean | undefined>): DialogStub {
  const queue = [...answers]
  return {
    open: jest.fn<DialogResult, [unknown, { data: ConfirmDialogData }]>(() => ({
      afterClosed: () => of(queue.length > 0 ? queue.shift() : true),
    })),
  }
}

describe('GitHubKeysPanelComponent', () => {
  let fixture: ComponentFixture<GitHubKeysPanelComponent>

  async function settle(): Promise<void> {
    for (let i = 0; i < 4; i++) {
      fixture.detectChanges()
      await fixture.whenStable()
      await Promise.resolve()
    }
    fixture.detectChanges()
  }

  async function setup(api: ApiStub, dialog: DialogStub = createDialog()): Promise<HTMLElement> {
    await TestBed.configureTestingModule({
      imports: [GitHubKeysPanelComponent],
      providers: [
        provideNoopAnimations(),
        { provide: FactoryApiService, useValue: api },
        { provide: MatDialog, useValue: dialog },
      ],
    }).compileComponents()
    fixture = TestBed.createComponent(GitHubKeysPanelComponent)
    await settle()
    return fixture.nativeElement as HTMLElement
  }

  function query<T extends HTMLElement>(host: HTMLElement, selector: string): T {
    const element = host.querySelector(selector)
    if (!element) throw new Error(`Expected element ${selector}`)
    return element as T
  }

  function row(host: HTMLElement, keyId: string): HTMLElement {
    return query(host, `[data-key-row][data-key-id="${keyId}"]`)
  }

  async function click(host: HTMLElement, selector: string): Promise<void> {
    query<HTMLButtonElement>(host, selector).click()
    await settle()
  }

  async function fill(host: HTMLElement, selector: string, value: string): Promise<void> {
    const input = query<HTMLInputElement>(host, selector)
    input.value = value
    input.dispatchEvent(new Event('input'))
    await settle()
  }

  async function pick(host: HTMLElement, workstreamId: string): Promise<void> {
    await click(host, `[data-workstream-id="${workstreamId}"]`)
  }

  async function pickTarget(host: HTMLElement, targetKey: string): Promise<void> {
    await click(host, `[data-target-key="${targetKey}"]`)
  }

  function optionLabels(host: HTMLElement): string[] {
    return Array.from(host.querySelectorAll('[data-key-workstream-option]')).map(
      (option) => option.querySelector('span')?.textContent?.trim() ?? ''
    )
  }

  /** Api whose keys overview is `namedOverview` and whose AgentOS catalog is `catalog`. */
  function namedApi(overrides: Partial<ApiStub> = {}): ApiStub {
    return createApi({
      getGitHubKeys: jest.fn().mockReturnValue(of(namedOverview)),
      getNamespaces: jest.fn().mockReturnValue(of(catalog)),
      ...overrides,
    })
  }

  const save = (host: HTMLElement) => query<HTMLButtonElement>(host, '[data-key-save]')

  it('lists the keys with their masked token, login, status and workstream names', async () => {
    const host = await setup(createApi())

    expect(query(host, '.sf-overline').textContent).toContain('CI integration')
    expect(query(host, '#github-keys-title').textContent).toContain('GitHub keys')
    expect(host.querySelectorAll('[data-key-row]')).toHaveLength(2)
    const first = row(host, 'k1')
    expect(query(first, '[data-key-name]').textContent).toContain('Team A')
    expect(query(first, '[data-key-masked]').textContent).toContain('ghp_…6789')
    expect(query(first, '[data-key-login]').textContent).toContain('@octocat')
    expect(query(first, '[data-key-pill]').textContent).toContain('Connected')
    expect(query(first, '[data-key-pill]').classList.contains('ds-status--success')).toBe(true)
    expect(query(first, '[data-key-workstreams]').textContent).toContain('One, Two')
    expect(query(row(host, 'k2'), '[data-key-workstreams]').textContent).toContain('Three')
    expect(query(row(host, 'k2'), '[data-key-masked]').textContent).toContain('****')
  })

  it.each([
    ['invalid', 'Invalid token', 'GitHub rejected this token (HTTP 401).', 'failed'],
    ['unreachable', 'Not verified', 'Migrated, not verified yet', 'waiting'],
  ] as const)('shows the %s status and its message', async (status, label, message, tone) => {
    const api = createApi({
      getGitHubKeys: jest
        .fn()
        .mockReturnValue(of({ keys: [key({ status, message })], workstreams: overview.workstreams })),
    })
    const host = await setup(api)

    expect(query(host, '[data-key-pill]').textContent).toContain(label)
    expect(query(host, '[data-key-pill]').classList.contains(`ds-status--${tone}`)).toBe(true)
    expect(query(host, '[data-key-message]').textContent).toContain(message)
  })

  it('shows the empty state when there is no key', async () => {
    const host = await setup(createApi({ getGitHubKeys: jest.fn().mockReturnValue(of(empty)) }))

    expect(query(host, '[data-keys-empty]').textContent).toContain(
      'No GitHub key yet. Namespaces without a key cannot run GitHub PR checks.'
    )
    expect(host.querySelector('[data-keys-table]')).toBeNull()
  })

  it('flags the live workstreams without a key, never the archived ones', async () => {
    const host = await setup(createApi())

    const items = Array.from(host.querySelectorAll('[data-keyless-item]')).map((item) => item.textContent?.trim())
    expect(items).toEqual(['Four'])
    expect(query(host, '[data-keyless]').textContent).toContain('PR checks are refused')
  })

  it('shows no keyless warning when every live workstream has a key', async () => {
    const api = createApi({
      getGitHubKeys: jest
        .fn()
        .mockReturnValue(of({ keys: overview.keys, workstreams: overview.workstreams.slice(0, 3) })),
    })
    const host = await setup(api)

    expect(host.querySelector('[data-keyless]')).toBeNull()
  })

  it('shows a load error with a Retry button that reloads', async () => {
    const error = apiError('HTTP_503', 'Keys unavailable', 503)
    const getGitHubKeys = jest
      .fn()
      .mockReturnValueOnce(throwError(() => error))
      .mockReturnValue(of(overview))
    const host = await setup(createApi({ getGitHubKeys }))

    expect(query(host, '[data-keys-load-error]').textContent).toContain('Keys unavailable')

    await click(host, '[data-keys-retry]')

    expect(getGitHubKeys).toHaveBeenCalledTimes(2)
    expect(host.querySelectorAll('[data-key-row]')).toHaveLength(2)
  })

  describe('form', () => {
    it('has a password token input that is never prefilled, with a show/hide toggle', async () => {
      const host = await setup(createApi())

      await click(host, '[data-key-add]')
      let input = query<HTMLInputElement>(host, '[data-key-token-input]')
      expect(input.type).toBe('password')
      expect(input.autocomplete).toBe('off')
      expect(input.value).toBe('')

      await click(host, '[data-key-token-toggle]')
      input = query<HTMLInputElement>(host, '[data-key-token-input]')
      expect(input.type).toBe('text')

      await click(host, '[data-key-cancel]')
      await click(host, '[data-key-edit]')
      input = query<HTMLInputElement>(host, '[data-key-token-input]')
      expect(input.type).toBe('password')
      expect(input.value).toBe('')
      expect(host.textContent).not.toContain('ghp_secret')
    })

    it('offers the live workstreams with the key each one currently has', async () => {
      const host = await setup(createApi())

      await click(host, '[data-key-add]')

      const options = Array.from(host.querySelectorAll('[data-key-workstream-option]')).map((option) =>
        option.textContent?.replace(/\s+/g, ' ').trim()
      )
      expect(options).toHaveLength(4)
      // Sorted by label: Four, One, Three, Two.
      expect(options[0]).toContain('Four')
      expect(options[0]).toContain('no key')
      expect(options[1]).toContain('One')
      expect(options[1]).toContain('uses “Team A”')
    })

    it('disables Save until the name and the token are filled when adding', async () => {
      const host = await setup(createApi())
      await click(host, '[data-key-add]')
      expect(save(host).disabled).toBe(true)

      await fill(host, '[data-key-name-input]', 'New')
      expect(save(host).disabled).toBe(true)

      await fill(host, '[data-key-token-input]', 'ghp_x')
      expect(save(host).disabled).toBe(false)
    })

    it('disables Save while editing until something changed', async () => {
      const host = await setup(createApi())
      await click(host, '[data-key-edit]')
      expect(save(host).disabled).toBe(true)

      await fill(host, '[data-key-name-input]', 'Renamed')

      expect(save(host).disabled).toBe(false)
    })
  })

  describe('create', () => {
    it('creates the key with the trimmed token, then assigns the picked workstreams without transfer', async () => {
      const created = key({ keyId: 'k3', name: 'New', workstreamIds: [] })
      const after: GitHubKeysOverview = {
        keys: [...overview.keys, created],
        workstreams: overview.workstreams,
      }
      const api = createApi({
        getGitHubKeys: jest.fn().mockReturnValueOnce(of(overview)).mockReturnValue(of(after)),
        createGitHubKey: jest.fn().mockReturnValue(of(created)),
      })
      const host = await setup(api)

      await click(host, '[data-key-add]')
      await fill(host, '[data-key-name-input]', ' New ')
      await fill(host, '[data-key-token-input]', '  ghp_secret_value  ')
      await pick(host, 'ws-4')
      await click(host, '[data-key-save]')

      expect(api.createGitHubKey).toHaveBeenCalledWith('New', 'ghp_secret_value')
      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledWith('k3', ['ws-4'], false, [])
      expect(host.querySelector('[data-key-form]')).toBeNull()
      expect(query(host, '[data-keys-feedback]').textContent).toContain('“New” saved')
      expect(host.textContent).not.toContain('ghp_secret_value')
    })

    it('does not call the assignment when no workstream is picked', async () => {
      const api = createApi()
      const host = await setup(api)

      await click(host, '[data-key-add]')
      await fill(host, '[data-key-name-input]', 'New')
      await fill(host, '[data-key-token-input]', 'ghp_x')
      await click(host, '[data-key-save]')

      expect(api.createGitHubKey).toHaveBeenCalledTimes(1)
      expect(api.assignGitHubKeyWorkstreams).not.toHaveBeenCalled()
    })

    it('keeps the form and the typed token when GitHub rejects it (422), nothing else is called', async () => {
      const api = createApi({
        createGitHubKey: jest
          .fn()
          .mockReturnValue(throwError(() => apiError('GITHUB_TOKEN_REJECTED', 'GitHub rejected this token', 422))),
      })
      const host = await setup(api)

      await click(host, '[data-key-add]')
      await fill(host, '[data-key-name-input]', 'New')
      await fill(host, '[data-key-token-input]', 'ghp_bad')
      await pick(host, 'ws-4')
      await click(host, '[data-key-save]')

      const error = query(host, '[data-key-form-error]')
      expect(error.textContent).toContain('GitHub rejected this token')
      expect(error.textContent).toContain('GITHUB_TOKEN_REJECTED')
      expect(query<HTMLInputElement>(host, '[data-key-token-input]').value).toBe('ghp_bad')
      expect(api.assignGitHubKeyWorkstreams).not.toHaveBeenCalled()
    })

    it('shows a name conflict (409) on the form', async () => {
      const api = createApi({
        createGitHubKey: jest
          .fn()
          .mockReturnValue(throwError(() => apiError('GITHUB_KEY_NAME_CONFLICT', 'Name already used', 409))),
      })
      const host = await setup(api)

      await click(host, '[data-key-add]')
      await fill(host, '[data-key-name-input]', 'Team A')
      await fill(host, '[data-key-token-input]', 'ghp_x')
      await click(host, '[data-key-save]')

      expect(query(host, '[data-key-form-error]').textContent).toContain('GITHUB_KEY_NAME_CONFLICT')
    })

    it('warns, without claiming a connection, when GitHub could not be reached', async () => {
      const api = createApi({
        createGitHubKey: jest.fn().mockReturnValue(of(key({ keyId: 'k3', name: 'New', status: 'unreachable' }))),
      })
      const host = await setup(api)

      await click(host, '[data-key-add]')
      await fill(host, '[data-key-name-input]', 'New')
      await fill(host, '[data-key-token-input]', 'ghp_x')
      await click(host, '[data-key-save]')

      const feedback = query(host, '[data-keys-feedback]')
      expect(feedback.classList.contains('ds-notice--warning')).toBe(true)
      expect(feedback.textContent).toContain('could not be reached')
    })

    it('never creates the key twice when the assignment fails: a retry only assigns', async () => {
      const created = key({ keyId: 'k3', name: 'New', workstreamIds: [] })
      const assign = jest
        .fn()
        .mockReturnValueOnce(throwError(() => apiError('WORKSTREAM_NOT_FOUND', 'Unknown workstream', 404)))
        .mockReturnValue(
          of({ key: created, workstreams: [], unassignedWorkstreamIds: [], transferredWorkstreamIds: [] })
        )
      const api = createApi({
        getGitHubKeys: jest
          .fn()
          .mockReturnValueOnce(of(overview))
          .mockReturnValue(of({ keys: [...overview.keys, created], workstreams: overview.workstreams })),
        createGitHubKey: jest.fn().mockReturnValue(of(created)),
        assignGitHubKeyWorkstreams: assign,
      })
      const host = await setup(api)

      await click(host, '[data-key-add]')
      await fill(host, '[data-key-name-input]', 'New')
      await fill(host, '[data-key-token-input]', 'ghp_x')
      await pick(host, 'ws-4')
      await click(host, '[data-key-save]')
      expect(query(host, '[data-key-form-error]').textContent).toContain('WORKSTREAM_NOT_FOUND')
      expect(query<HTMLInputElement>(host, '[data-key-token-input]').value).toBe('')

      await click(host, '[data-key-save]')

      expect(api.createGitHubKey).toHaveBeenCalledTimes(1)
      expect(assign).toHaveBeenCalledTimes(2)
      expect(host.querySelector('[data-key-form]')).toBeNull()
    })
  })

  describe('edit', () => {
    it('renames a key without touching its token or its workstreams', async () => {
      const api = createApi()
      const host = await setup(api)

      await click(row(host, 'k1'), '[data-key-edit]')
      await fill(host, '[data-key-name-input]', 'Renamed')
      await click(host, '[data-key-save]')

      expect(api.updateGitHubKey).toHaveBeenCalledWith('k1', { name: 'Renamed' })
      expect(api.assignGitHubKeyWorkstreams).not.toHaveBeenCalled()
    })

    it('replaces the token, clears the typed value and sends nothing else', async () => {
      const api = createApi()
      const host = await setup(api)

      await click(row(host, 'k1'), '[data-key-edit]')
      await fill(host, '[data-key-token-input]', ' ghp_new_token ')
      await click(host, '[data-key-save]')

      expect(api.updateGitHubKey).toHaveBeenCalledWith('k1', { token: 'ghp_new_token' })
      expect(api.assignGitHubKeyWorkstreams).not.toHaveBeenCalled()
      expect(host.querySelector('[data-key-form]')).toBeNull()
      expect(host.textContent).not.toContain('ghp_new_token')

      await click(row(host, 'k1'), '[data-key-edit]')
      expect(query<HTMLInputElement>(host, '[data-key-token-input]').value).toBe('')
    })

    it('keeps the typed token and the previous one stored when the new token is rejected (422)', async () => {
      const api = createApi({
        updateGitHubKey: jest
          .fn()
          .mockReturnValue(throwError(() => apiError('GITHUB_TOKEN_REJECTED', 'GitHub rejected this token', 422))),
      })
      const host = await setup(api)

      await click(row(host, 'k1'), '[data-key-edit]')
      await fill(host, '[data-key-token-input]', 'ghp_bad')
      await click(host, '[data-key-save]')

      expect(query(host, '[data-key-form-error]').textContent).toContain('GITHUB_TOKEN_REJECTED')
      expect(query<HTMLInputElement>(host, '[data-key-token-input]').value).toBe('ghp_bad')
    })

    it('assigns a keyless workstream without any confirmation', async () => {
      const dialog = createDialog()
      const api = createApi()
      const host = await setup(api, dialog)

      await click(row(host, 'k1'), '[data-key-edit]')
      await pick(host, 'ws-4')
      await click(host, '[data-key-save]')

      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledTimes(1)
      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledWith('k1', ['ws-1', 'ws-2', 'ws-4'], false, [])
      expect(dialog.open).not.toHaveBeenCalled()
    })

    it('on 409 asks to confirm the transfer, then resends with transfer: true', async () => {
      const conflicts = [{ workstreamId: 'ws-1', workstreamName: 'One', currentKeyId: 'k1', currentKeyName: 'Team A' }]
      const assign = jest
        .fn()
        .mockReturnValueOnce(
          throwError(() => apiError('GITHUB_KEY_TRANSFER_REQUIRED', 'transfer required', 409, { conflicts }))
        )
        .mockReturnValue(
          of({
            key: key({ keyId: 'k2' }),
            workstreams: [],
            unassignedWorkstreamIds: [],
            transferredWorkstreamIds: ['ws-1'],
          })
        )
      const dialog = createDialog(true)
      const api = createApi({ assignGitHubKeyWorkstreams: assign })
      const host = await setup(api, dialog)

      await click(row(host, 'k2'), '[data-key-edit]')
      await pick(host, 'ws-1')
      await click(host, '[data-key-save]')

      expect(assign).toHaveBeenNthCalledWith(1, 'k2', ['ws-3', 'ws-1'], false, [])
      expect(dialog.open).toHaveBeenCalledTimes(1)
      const [component, config] = dialog.open.mock.calls[0]
      expect(component).toBe(ConfirmDialogComponent)
      expect(config.data.title).toBe('Transfer 1 namespace from “Team A” to “Team B”?')
      expect(config.data.detail).toContain('One (from Team A)')
      expect(assign).toHaveBeenNthCalledWith(2, 'k2', ['ws-3', 'ws-1'], true, [])
      expect(host.querySelector('[data-key-form]')).toBeNull()
    })

    it('sends nothing more when the transfer is cancelled, and keeps the form open', async () => {
      const conflicts = [{ workstreamId: 'ws-1', workstreamName: 'One', currentKeyId: 'k1', currentKeyName: 'Team A' }]
      const assign = jest
        .fn()
        .mockReturnValue(
          throwError(() => apiError('GITHUB_KEY_TRANSFER_REQUIRED', 'transfer required', 409, { conflicts }))
        )
      const dialog = createDialog(false)
      const api = createApi({ assignGitHubKeyWorkstreams: assign })
      const host = await setup(api, dialog)

      await click(row(host, 'k2'), '[data-key-edit]')
      await pick(host, 'ws-1')
      await click(host, '[data-key-save]')

      expect(assign).toHaveBeenCalledTimes(1)
      expect(assign).toHaveBeenCalledWith('k2', ['ws-3', 'ws-1'], false, [])
      expect(query(host, '[data-key-form-error]').textContent).toContain('Transfer cancelled')
    })

    it('confirms before removing workstreams from a key, listing them', async () => {
      const dialog = createDialog(true)
      const api = createApi()
      const host = await setup(api, dialog)

      await click(row(host, 'k1'), '[data-key-edit]')
      await pick(host, 'ws-1')
      await click(host, '[data-key-save]')

      expect(dialog.open).toHaveBeenCalledTimes(1)
      const { data } = dialog.open.mock.calls[0][1]
      expect(data.title).toContain('Remove 1 namespace from “Team A”')
      expect(data.message).toContain('They will have no GitHub key: their PR checks will fail until a key is assigned.')
      expect(data.detail).toBe('One')
      expect(data.destructive).toBe(true)
      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledWith('k1', ['ws-2'], false, [])
    })

    it('sends nothing when the removal of workstreams is declined', async () => {
      const dialog = createDialog(false)
      const api = createApi()
      const host = await setup(api, dialog)

      await click(row(host, 'k1'), '[data-key-edit]')
      await fill(host, '[data-key-name-input]', 'Renamed')
      await pick(host, 'ws-1')
      await click(host, '[data-key-save]')

      expect(api.updateGitHubKey).not.toHaveBeenCalled()
      expect(api.assignGitHubKeyWorkstreams).not.toHaveBeenCalled()
      expect(host.querySelector('[data-key-form]')).not.toBeNull()
    })
  })

  describe('namespace names and namespaces without a workstream', () => {
    it('opening the panel and its form only reads the keys and the namespaces', async () => {
      const api = namedApi()
      const host = await setup(api)

      await click(row(host, 'k1'), '[data-key-edit]')
      await click(host, '[data-key-cancel]')

      expect(api.getGitHubKeys).toHaveBeenCalledTimes(1)
      expect(api.getNamespaces).toHaveBeenCalledTimes(1)
      expect(api.createGitHubKey).not.toHaveBeenCalled()
      expect(api.updateGitHubKey).not.toHaveBeenCalled()
      expect(api.assignGitHubKeyWorkstreams).not.toHaveBeenCalled()
      expect(api.deleteGitHubKey).not.toHaveBeenCalled()
      expect(api.testGitHubKey).not.toHaveBeenCalled()
    })

    it('shows the AgentOS names, not the stored “Namespace <uuid>”, in the table and the keyless banner', async () => {
      const host = await setup(namedApi())

      expect(query(row(host, 'k1'), '[data-key-workstreams]').textContent).toContain('Payments')
      expect(host.textContent).not.toContain('Namespace aaaaaaaa')
      expect(host.textContent).not.toContain('Namespace bbbbbbbb')
      const keyless = Array.from(host.querySelectorAll('[data-keyless-item]')).map((item) => item.textContent?.trim())
      expect(keyless).toEqual(['Billing'])
    })

    it('offers every accessible namespace, including one without a workstream, by name', async () => {
      const host = await setup(namedApi())

      await click(row(host, 'k2'), '[data-key-edit]')

      expect(optionLabels(host)).toEqual(['Billing', 'Fresh project', 'Payments'])
      const fresh = query<HTMLInputElement>(host, `[data-target-key="ns:${NS_FRESH}"]`)
      expect(fresh.getAttribute('data-namespace-id')).toBe(NS_FRESH)
      expect(fresh.hasAttribute('data-workstream-id')).toBe(false)
      const payments = query<HTMLInputElement>(host, '[data-target-key="ws:ws-pay"]')
      expect(payments.getAttribute('data-workstream-id')).toBe('ws-pay')
      expect(payments.getAttribute('data-namespace-id')).toBe(NS_PAYMENTS)
      const hints = Array.from(host.querySelectorAll('[data-key-workstream-hint]')).map((hint) =>
        hint.textContent?.trim()
      )
      expect(hints).toEqual(['no key', 'no key', 'uses “Team A” — transfer'])
    })

    it('assigns a namespace without workstream by its id, next to the workstreams the key holds', async () => {
      const api = namedApi()
      const dialog = createDialog()
      const host = await setup(api, dialog)

      await click(row(host, 'k1'), '[data-key-edit]')
      expect(save(host).disabled).toBe(true)
      await pickTarget(host, `ns:${NS_FRESH}`)
      expect(save(host).disabled).toBe(false)
      await click(host, '[data-key-save]')

      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledTimes(1)
      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledWith('k1', ['ws-pay'], false, [NS_FRESH])
      expect(dialog.open).not.toHaveBeenCalled()
      expect(host.querySelector('[data-key-form]')).toBeNull()
    })

    it('creates a key and assigns it to a namespace that never had a workstream', async () => {
      const created = key({ keyId: 'k3', name: 'New', workstreamIds: [] })
      const api = namedApi({ createGitHubKey: jest.fn().mockReturnValue(of(created)) })
      const host = await setup(api)

      await click(host, '[data-key-add]')
      await fill(host, '[data-key-name-input]', 'New')
      await fill(host, '[data-key-token-input]', 'ghp_x')
      await pickTarget(host, `ns:${NS_FRESH}`)
      await click(host, '[data-key-save]')

      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledWith('k3', [], false, [NS_FRESH])
    })

    it('names the namespaces in the delete and unassign confirmations', async () => {
      const dialog = createDialog(true, true)
      const api = namedApi()
      const host = await setup(api, dialog)

      await click(row(host, 'k1'), '[data-key-delete]')
      expect(dialog.open.mock.calls[0][1].data.detail).toBe('Payments')

      await click(row(host, 'k1'), '[data-key-edit]')
      await pick(host, 'ws-pay')
      await click(host, '[data-key-save]')
      const unassign = dialog.open.mock.calls[1][1].data
      expect(unassign.title).toBe('Remove 1 namespace from “Team A”?')
      expect(unassign.detail).toBe('Payments')
    })

    it('confirms a transfer by name and resends the same targets with transfer: true', async () => {
      const conflicts = [
        {
          workstreamId: 'ws-pay',
          workstreamName: `Namespace ${NS_PAYMENTS}`,
          namespaceId: NS_PAYMENTS,
          currentKeyId: 'k1',
          currentKeyName: 'Team A',
        },
      ]
      const assign = jest
        .fn()
        .mockReturnValueOnce(
          throwError(() => apiError('GITHUB_KEY_TRANSFER_REQUIRED', 'transfer required', 409, { conflicts }))
        )
        .mockReturnValue(
          of({
            key: key({ keyId: 'k2' }),
            workstreams: [],
            unassignedWorkstreamIds: [],
            transferredWorkstreamIds: ['ws-pay'],
          })
        )
      const dialog = createDialog(true)
      const api = namedApi({ assignGitHubKeyWorkstreams: assign })
      const host = await setup(api, dialog)

      await click(row(host, 'k2'), '[data-key-edit]')
      await pickTarget(host, 'ws:ws-pay')
      await pickTarget(host, `ns:${NS_FRESH}`)
      await click(host, '[data-key-save]')

      expect(assign).toHaveBeenNthCalledWith(1, 'k2', ['ws-pay'], false, [NS_FRESH])
      const { data } = dialog.open.mock.calls[0][1]
      expect(data.detail).toBe('Payments (from Team A)')
      expect(data.detail).not.toContain('Namespace aaaaaaaa')
      expect(assign).toHaveBeenNthCalledWith(2, 'k2', ['ws-pay'], true, [NS_FRESH])
    })

    it('names a transfer conflict by its namespace when the workstream is unknown to the overview', async () => {
      const conflicts = [
        {
          workstreamId: 'ws-elsewhere',
          workstreamName: 'Namespace x',
          namespaceId: NS_BILLING.toUpperCase(),
          currentKeyId: 'k1',
          currentKeyName: 'Team A',
        },
      ]
      const assign = jest
        .fn()
        .mockReturnValueOnce(
          throwError(() => apiError('GITHUB_KEY_TRANSFER_REQUIRED', 'transfer required', 409, { conflicts }))
        )
        .mockReturnValue(of({ key: key(), workstreams: [], unassignedWorkstreamIds: [], transferredWorkstreamIds: [] }))
      const dialog = createDialog(true)
      const host = await setup(namedApi({ assignGitHubKeyWorkstreams: assign }), dialog)

      await click(row(host, 'k2'), '[data-key-edit]')
      await pickTarget(host, `ns:${NS_FRESH}`)
      await click(host, '[data-key-save]')

      expect(dialog.open.mock.calls[0][1].data.detail).toBe('Billing (from Team A)')
    })

    it('shows the refusal of an unknown or inaccessible namespace on the form and keeps it open', async () => {
      const assign = jest
        .fn()
        .mockReturnValue(
          throwError(() =>
            apiError('NAMESPACE_NOT_FOUND', 'Unknown or inaccessible namespace', 404, { namespaceIds: [NS_FRESH] })
          )
        )
      const host = await setup(namedApi({ assignGitHubKeyWorkstreams: assign }))

      await click(row(host, 'k1'), '[data-key-edit]')
      await pickTarget(host, `ns:${NS_FRESH}`)
      await click(host, '[data-key-save]')

      expect(query(host, '[data-key-form-error]').textContent).toContain('NAMESPACE_NOT_FOUND')
      expect(host.querySelector('[data-key-form]')).not.toBeNull()
    })

    it('disambiguates two namespaces that share a name with a short id', async () => {
      const api = namedApi({
        getNamespaces: jest.fn().mockReturnValue(
          of([
            { id: NS_PAYMENTS, name: 'Same' },
            { id: NS_FRESH, name: 'Same' },
          ])
        ),
      })
      const host = await setup(api)

      await click(row(host, 'k2'), '[data-key-edit]')

      expect(optionLabels(host)).toEqual([`Namespace ${NS_BILLING}`, 'Same · aaaaaaaa', 'Same · cccccccc'])
    })

    it('keeps a held workstream whose namespace is not in the catalog listed, selected and sent on save', async () => {
      const overviewWithLegacy: GitHubKeysOverview = {
        keys: [key({ workstreamIds: ['ws-pay', 'ws-old'] })],
        workstreams: [
          ...namedOverview.workstreams,
          { workstreamId: 'ws-old', name: 'Legacy name', namespaceId: NS_LEGACY, status: 'active', githubKeyId: 'k1' },
        ],
      }
      const api = namedApi({ getGitHubKeys: jest.fn().mockReturnValue(of(overviewWithLegacy)) })
      const host = await setup(api)

      expect(query(row(host, 'k1'), '[data-key-workstreams]').textContent).toContain('Legacy name')
      await click(row(host, 'k1'), '[data-key-edit]')
      expect(optionLabels(host)).toContain('Legacy name')
      expect(query<HTMLInputElement>(host, '[data-target-key="ws:ws-old"]').checked).toBe(true)
      await pickTarget(host, `ns:${NS_FRESH}`)
      await click(host, '[data-key-save]')

      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledWith('k1', ['ws-pay', 'ws-old'], false, [NS_FRESH])
    })

    it('shows an explicit error, not an empty list, when the namespaces cannot be listed, and retries', async () => {
      const getNamespaces = jest
        .fn()
        .mockReturnValueOnce(throwError(() => apiError('HTTP_502', 'AgentOS unavailable', 502)))
        .mockReturnValue(of(catalog))
      const api = namedApi({ getNamespaces })
      const host = await setup(api)

      const banner = query(host, '[data-namespaces-error]')
      expect(banner.textContent).toContain('AgentOS unavailable')
      expect(banner.textContent).toContain('HTTP_502')
      expect(banner.textContent).toContain('without a workstream cannot be selected')
      expect(query(row(host, 'k1'), '[data-key-workstreams]').textContent).toContain(`Namespace ${NS_PAYMENTS}`)
      expect(host.querySelector('[data-key-edit]')).not.toBeNull()

      await click(row(host, 'k2'), '[data-key-edit]')
      expect(optionLabels(host)).toEqual([`Namespace ${NS_PAYMENTS}`, `Namespace ${NS_BILLING}`])
      await click(host, '[data-key-cancel]')

      await click(host, '[data-namespaces-retry]')

      expect(getNamespaces).toHaveBeenCalledTimes(2)
      expect(host.querySelector('[data-namespaces-error]')).toBeNull()
      expect(query(row(host, 'k1'), '[data-key-workstreams]').textContent).toContain('Payments')
    })
  })

  describe('delete', () => {
    it('lists the impacted workstreams in the confirmation, then deletes', async () => {
      const dialog = createDialog(true)
      const api = createApi()
      const host = await setup(api, dialog)

      await click(row(host, 'k1'), '[data-key-delete]')

      const { data } = dialog.open.mock.calls[0][1]
      expect(data.title).toBe('Delete GitHub key “Team A”?')
      expect(data.message).toContain('2 namespaces will lose this key.')
      expect(data.message).toContain('their PR checks will fail until a key is assigned')
      expect(data.detail).toBe('One, Two')
      expect(data.destructive).toBe(true)
      expect(api.deleteGitHubKey).toHaveBeenCalledWith('k1')
      expect(query(host, '[data-keys-feedback]').textContent).toContain('2 namespaces left without a key')
    })

    it('does not delete when the confirmation is cancelled', async () => {
      const api = createApi()
      const host = await setup(api, createDialog(false))

      await click(row(host, 'k1'), '[data-key-delete]')

      expect(api.deleteGitHubKey).not.toHaveBeenCalled()
    })

    it('shows the API error when the deletion fails', async () => {
      const api = createApi({
        deleteGitHubKey: jest
          .fn()
          .mockReturnValue(throwError(() => apiError('GITHUB_KEY_NOT_FOUND', 'unknown key', 404))),
      })
      const host = await setup(api)

      await click(row(host, 'k1'), '[data-key-delete]')

      const feedback = query(host, '[data-keys-feedback]')
      expect(feedback.classList.contains('ds-notice--error')).toBe(true)
      expect(feedback.textContent).toContain('GITHUB_KEY_NOT_FOUND')
    })
  })

  describe('test', () => {
    it('re-tests the key and confirms the connection in green', async () => {
      const api = createApi()
      const host = await setup(api)

      await click(row(host, 'k1'), '[data-key-test]')

      expect(api.testGitHubKey).toHaveBeenCalledWith('k1')
      const feedback = query(host, '[data-keys-feedback]')
      expect(feedback.classList.contains('ds-notice--success')).toBe(true)
      expect(feedback.textContent).toContain('“Team A” is connected as @octocat')
    })

    it('reports a revoked token in red with the server message', async () => {
      const api = createApi({
        testGitHubKey: jest
          .fn()
          .mockReturnValue(of(key({ status: 'invalid', message: 'GitHub rejected this token (HTTP 401).' }))),
      })
      const host = await setup(api)

      await click(row(host, 'k1'), '[data-key-test]')

      const feedback = query(host, '[data-keys-feedback]')
      expect(feedback.classList.contains('ds-notice--error')).toBe(true)
      expect(feedback.textContent).toContain('HTTP 401')
    })
  })
})
