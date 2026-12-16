import { TestBed } from '@angular/core/testing'
import { of, throwError } from 'rxjs'
import { FactoryApiError, FactoryApiService, GitHubKey, GitHubKeysOverview } from './factory-api.service'
import { GitHubKeysStateService } from './github-keys-state.service'

const key: GitHubKey = {
  keyId: 'k1',
  name: 'Team A',
  configured: true,
  maskedToken: 'ghp_…6789',
  status: 'connected',
  login: 'octocat',
  workstreamIds: ['ws-1'],
  createdAt: '2026-01-01T00:00:00Z',
  updatedAt: '2026-01-01T00:00:00Z',
}
const overview: GitHubKeysOverview = {
  keys: [key],
  workstreams: [{ workstreamId: 'ws-1', name: 'One', status: 'active', githubKeyId: 'k1' }],
}
const refreshed: GitHubKeysOverview = { keys: [], workstreams: [] }
const catalogPayload = [
  { id: 'ns-b', name: 'Beta' },
  { id: 'ns-a', name: 'Alpha' },
]

function apiError(code: string, status: number): FactoryApiError {
  return { code, message: code, status, raw: null }
}

describe('GitHubKeysStateService', () => {
  function setup(api: Partial<Record<keyof FactoryApiService, jest.Mock>>): GitHubKeysStateService {
    TestBed.configureTestingModule({
      providers: [
        GitHubKeysStateService,
        {
          provide: FactoryApiService,
          useValue: { getNamespaces: jest.fn().mockReturnValue(of(catalogPayload)), ...api },
        },
      ],
    })
    return TestBed.inject(GitHubKeysStateService)
  }

  it('loads the overview and the namespace catalog, sorted by name', () => {
    const state = setup({ getGitHubKeys: jest.fn().mockReturnValue(of(overview)) })

    state.load()

    expect(state.overview()).toEqual(overview)
    expect(state.namespaces()).toEqual([
      { id: 'ns-a', name: 'Alpha' },
      { id: 'ns-b', name: 'Beta' },
    ])
    expect(state.loading()).toBe(false)
    expect(state.error()).toBeNull()
    expect(state.namespacesError()).toBeNull()
  })

  it('reads only: load() never calls a write method', () => {
    const api = {
      getGitHubKeys: jest.fn().mockReturnValue(of(overview)),
      createGitHubKey: jest.fn(),
      updateGitHubKey: jest.fn(),
      assignGitHubKeyWorkstreams: jest.fn(),
      deleteGitHubKey: jest.fn(),
      testGitHubKey: jest.fn(),
    }
    const state = setup(api)

    state.load()
    state.load()

    expect(api.createGitHubKey).not.toHaveBeenCalled()
    expect(api.updateGitHubKey).not.toHaveBeenCalled()
    expect(api.assignGitHubKeyWorkstreams).not.toHaveBeenCalled()
    expect(api.deleteGitHubKey).not.toHaveBeenCalled()
    expect(api.testGitHubKey).not.toHaveBeenCalled()
  })

  it('a catalog failure is an explicit error, never an empty list, and the overview stays loaded', () => {
    const failure = apiError('HTTP_502', 502)
    const state = setup({
      getGitHubKeys: jest.fn().mockReturnValue(of(overview)),
      getNamespaces: jest.fn().mockReturnValue(throwError(() => failure)),
    })

    state.load()

    expect(state.namespaces()).toBeNull()
    expect(state.namespacesError()).toEqual(failure)
    expect(state.overview()).toEqual(overview)
    expect(state.error()).toBeNull()
    expect(state.loading()).toBe(false)
  })

  it('keeps the previous catalog when a refresh fails, and clears the error when it succeeds again', () => {
    const failure = apiError('HTTP_502', 502)
    const getNamespaces = jest
      .fn()
      .mockReturnValueOnce(of(catalogPayload))
      .mockReturnValueOnce(throwError(() => failure))
      .mockReturnValue(of(catalogPayload))
    const state = setup({ getGitHubKeys: jest.fn().mockReturnValue(of(overview)), getNamespaces })

    state.load()
    state.load()
    expect(state.namespaces()).toHaveLength(2)
    expect(state.namespacesError()).toEqual(failure)

    state.load()
    expect(state.namespacesError()).toBeNull()
  })

  it('an overview failure is reported while the catalog is still loaded', () => {
    const error = apiError('HTTP_503', 503)
    const state = setup({ getGitHubKeys: jest.fn().mockReturnValue(throwError(() => error)) })

    state.load()

    expect(state.overview()).toBeNull()
    expect(state.error()).toEqual(error)
    expect(state.namespaces()).toHaveLength(2)
    expect(state.loading()).toBe(false)
  })

  it('exposes a load failure and keeps no overview', () => {
    const error: FactoryApiError = { code: 'HTTP_503', message: 'down', status: 503, raw: null }
    const state = setup({ getGitHubKeys: jest.fn().mockReturnValue(throwError(() => error)) })

    state.load()

    expect(state.overview()).toBeNull()
    expect(state.error()).toEqual(error)
    expect(state.loading()).toBe(false)
  })

  it('every command emits its result and refreshes the overview', () => {
    const api = {
      getGitHubKeys: jest.fn().mockReturnValueOnce(of(overview)).mockReturnValue(of(refreshed)),
      createGitHubKey: jest.fn().mockReturnValue(of(key)),
      updateGitHubKey: jest.fn().mockReturnValue(of(key)),
      assignGitHubKeyWorkstreams: jest.fn().mockReturnValue(of({ key, workstreams: [] })),
      deleteGitHubKey: jest.fn().mockReturnValue(of({ deletedKeyId: 'k1', unassignedWorkstreamIds: ['ws-1'] })),
      testGitHubKey: jest.fn().mockReturnValue(of(key)),
    }
    const state = setup(api)
    state.load()
    const results: unknown[] = []

    state.create('Team A', 'ghp_secret').subscribe((value) => results.push(value))
    expect(api.createGitHubKey).toHaveBeenCalledWith('Team A', 'ghp_secret')
    state.update('k1', { name: 'Renamed' }).subscribe((value) => results.push(value))
    expect(api.updateGitHubKey).toHaveBeenCalledWith('k1', { name: 'Renamed' })
    state.assign('k1', ['ws-1'], ['ns-9'], true).subscribe((value) => results.push(value))
    expect(api.assignGitHubKeyWorkstreams).toHaveBeenCalledWith('k1', ['ws-1'], true, ['ns-9'])
    state.remove('k1').subscribe((value) => results.push(value))
    expect(api.deleteGitHubKey).toHaveBeenCalledWith('k1')
    state.test('k1').subscribe((value) => results.push(value))
    expect(api.testGitHubKey).toHaveBeenCalledWith('k1')

    expect(results).toHaveLength(5)
    expect(results[0]).toEqual(key)
    expect(results[3]).toEqual({ deletedKeyId: 'k1', unassignedWorkstreamIds: ['ws-1'] })
    // 1 load + 1 refresh per command.
    expect(api.getGitHubKeys).toHaveBeenCalledTimes(6)
    expect(state.overview()).toEqual(refreshed)
    expect(state.saving()).toBe(false)
    expect(state.error()).toBeNull()
  })

  it('a failing command sets the error, rethrows it, does not refresh and keeps the overview', () => {
    const error: FactoryApiError = { code: 'GITHUB_TOKEN_REJECTED', message: 'rejected', status: 422, raw: null }
    const api = {
      getGitHubKeys: jest.fn().mockReturnValue(of(overview)),
      createGitHubKey: jest.fn().mockReturnValue(throwError(() => error)),
    }
    const state = setup(api)
    state.load()
    let thrown: FactoryApiError | undefined

    state.create('Team A', 'bad').subscribe({ error: (e: FactoryApiError) => (thrown = e) })

    expect(thrown).toEqual(error)
    expect(state.error()).toEqual(error)
    expect(state.overview()).toEqual(overview)
    expect(api.getGitHubKeys).toHaveBeenCalledTimes(1)
    expect(state.saving()).toBe(false)
  })

  it('a command that succeeded is still reported when the refresh fails', () => {
    const refreshError: FactoryApiError = { code: 'HTTP_503', message: 'down', status: 503, raw: null }
    const api = {
      getGitHubKeys: jest
        .fn()
        .mockReturnValueOnce(of(overview))
        .mockReturnValue(throwError(() => refreshError)),
      testGitHubKey: jest.fn().mockReturnValue(of(key)),
    }
    const state = setup(api)
    state.load()
    const results: unknown[] = []
    let thrown: unknown

    state.test('k1').subscribe({ next: (value) => results.push(value), error: (e) => (thrown = e) })

    expect(results).toEqual([key])
    expect(thrown).toBeUndefined()
    expect(state.error()).toEqual(refreshError)
    expect(state.overview()).toEqual(overview)
  })
})
