import { TestBed } from '@angular/core/testing'
import { VersionControllerService } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { AppVersionStateService } from './app-version-state.service'

describe('AppVersionStateService', () => {
  let api: { getVersion: jest.Mock }

  function create(): AppVersionStateService {
    TestBed.configureTestingModule({ providers: [{ provide: VersionControllerService, useValue: api }] })
    return TestBed.inject(AppVersionStateService)
  }

  beforeEach(() => {
    api = { getVersion: jest.fn() }
  })

  afterEach(() => TestBed.resetTestingModule())

  it('shows the short form of a release version, with the version itself for the tooltip', () => {
    api.getVersion.mockReturnValue(of({ version: '1.4.2' }))
    const state = create()

    state.load()

    expect(state.label()).toBe('v1.4.2')
    expect(state.fullVersion()).toBe('1.4.2')
  })

  it('cuts a workstream prerelease to its leading X.Y.Z and keeps the full version for the tooltip', () => {
    api.getVersion.mockReturnValue(of({ version: '0.0.0-workstream-forge.12' }))
    const state = create()

    state.load()

    expect(state.label()).toBe('v0.0.0')
    expect(state.fullVersion()).toBe('0.0.0-workstream-forge.12')
  })

  it('has no label before the answer', () => {
    api.getVersion.mockReturnValue(new Subject())
    const state = create()

    state.load()

    expect(state.label()).toBeNull()
    expect(state.fullVersion()).toBeNull()
  })

  it.each([
    ['a null version', { version: null }],
    ['a missing version', {}],
    ['an empty version', { version: '' }],
    ['a blank version', { version: '   ' }],
  ])('says version unknown for %s, with nothing for the tooltip', (_name, response) => {
    api.getVersion.mockReturnValue(of(response))
    const state = create()

    state.load()

    expect(state.label()).toBe('version unknown')
    expect(state.fullVersion()).toBeNull()
  })

  it('says version unknown for a version without a leading X.Y.Z, and keeps the raw value for the tooltip', () => {
    api.getVersion.mockReturnValue(of({ version: 'dev' }))
    const state = create()

    state.load()

    expect(state.label()).toBe('version unknown')
    expect(state.fullVersion()).toBe('dev')
  })

  it.each([
    ['a 404 from an older AgentOS', { status: 404 }],
    ['a 500', { status: 500 }],
    ['a network error', new Error('offline')],
  ])('says version unknown after %s, without rethrowing', (_name, failure) => {
    api.getVersion.mockReturnValue(throwError(() => failure))
    const state = create()

    expect(() => state.load()).not.toThrow()

    expect(state.label()).toBe('version unknown')
    expect(state.fullVersion()).toBeNull()
  })

  it('says version unknown when the request cannot even be built', () => {
    api.getVersion.mockImplementation(() => {
      throw new Error('no client')
    })
    const state = create()

    expect(() => state.load()).not.toThrow()

    expect(state.label()).toBe('version unknown')
  })

  it('sends one request however many times it is asked to load, and does not retry a failure', () => {
    api.getVersion.mockReturnValue(throwError(() => new Error('offline')))
    const state = create()

    state.load()
    state.load()
    TestBed.inject(AppVersionStateService).load()

    expect(api.getVersion).toHaveBeenCalledTimes(1)
  })
})
