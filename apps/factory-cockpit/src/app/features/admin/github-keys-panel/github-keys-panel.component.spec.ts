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

interface ApiStub {
  getGitHubKeys: jest.Mock
  createGitHubKey: jest.Mock
  updateGitHubKey: jest.Mock
  assignGitHubKeyWorkstreams: jest.Mock
  deleteGitHubKey: jest.Mock
  testGitHubKey: jest.Mock
}

function createApi(overrides: Partial<ApiStub> = {}): ApiStub {
  return {
    getGitHubKeys: jest.fn().mockReturnValue(of(overview)),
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
    expect(query(first, '[data-key-pill]').classList.contains('pill--connected')).toBe(true)
    expect(query(first, '[data-key-workstreams]').textContent).toContain('One, Two')
    expect(query(row(host, 'k2'), '[data-key-workstreams]').textContent).toContain('Three')
    expect(query(row(host, 'k2'), '[data-key-masked]').textContent).toContain('****')
  })

  it.each([
    ['invalid', 'Invalid token', 'GitHub rejected this token (HTTP 401).'],
    ['unreachable', 'Not verified', 'Migrated, not verified yet'],
  ] as const)('shows the %s status and its message', async (status, label, message) => {
    const api = createApi({
      getGitHubKeys: jest
        .fn()
        .mockReturnValue(of({ keys: [key({ status, message })], workstreams: overview.workstreams })),
    })
    const host = await setup(api)

    expect(query(host, '[data-key-pill]').textContent).toContain(label)
    expect(query(host, '[data-key-pill]').classList.contains(`pill--${status}`)).toBe(true)
    expect(query(host, '[data-key-message]').textContent).toContain(message)
  })

  it('shows the empty state when there is no key', async () => {
    const host = await setup(createApi({ getGitHubKeys: jest.fn().mockReturnValue(of(empty)) }))

    expect(query(host, '[data-keys-empty]').textContent).toContain(
      'No GitHub key yet. Workstreams without a key cannot run GitHub PR checks.'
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
      expect(options[0]).toContain('One')
      expect(options[0]).toContain('uses “Team A”')
      expect(options[3]).toContain('Four')
      expect(options[3]).toContain('no key')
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
      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledWith('k3', ['ws-4'], false)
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
      expect(feedback.classList.contains('banner--warn')).toBe(true)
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
      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledWith('k1', ['ws-1', 'ws-2', 'ws-4'], false)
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

      expect(assign).toHaveBeenNthCalledWith(1, 'k2', ['ws-3', 'ws-1'], false)
      expect(dialog.open).toHaveBeenCalledTimes(1)
      const [component, config] = dialog.open.mock.calls[0]
      expect(component).toBe(ConfirmDialogComponent)
      expect(config.data.title).toBe('Transfer 1 workstream from “Team A” to “Team B”?')
      expect(config.data.detail).toContain('One (from Team A)')
      expect(assign).toHaveBeenNthCalledWith(2, 'k2', ['ws-3', 'ws-1'], true)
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
      expect(assign).toHaveBeenCalledWith('k2', ['ws-3', 'ws-1'], false)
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
      expect(data.title).toContain('Remove 1 workstream from “Team A”')
      expect(data.message).toContain('They will have no GitHub key: their PR checks will fail until a key is assigned.')
      expect(data.detail).toBe('One')
      expect(data.destructive).toBe(true)
      expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledWith('k1', ['ws-2'], false)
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

  describe('delete', () => {
    it('lists the impacted workstreams in the confirmation, then deletes', async () => {
      const dialog = createDialog(true)
      const api = createApi()
      const host = await setup(api, dialog)

      await click(row(host, 'k1'), '[data-key-delete]')

      const { data } = dialog.open.mock.calls[0][1]
      expect(data.title).toBe('Delete GitHub key “Team A”?')
      expect(data.message).toContain('2 workstreams will lose this key.')
      expect(data.message).toContain('their PR checks will fail until a key is assigned')
      expect(data.detail).toBe('One, Two')
      expect(data.destructive).toBe(true)
      expect(api.deleteGitHubKey).toHaveBeenCalledWith('k1')
      expect(query(host, '[data-keys-feedback]').textContent).toContain('2 workstreams left without a key')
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
      expect(feedback.classList.contains('banner--error')).toBe(true)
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
      expect(feedback.classList.contains('banner--success')).toBe(true)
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
      expect(feedback.classList.contains('banner--error')).toBe(true)
      expect(feedback.textContent).toContain('HTTP 401')
    })
  })
})
