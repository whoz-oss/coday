import { signal } from '@angular/core'
import { fakeAsync, TestBed, tick } from '@angular/core/testing'
import {
  EffectiveSettings,
  NamespaceEffectiveSettingsControllerService,
  ReasoningEffort,
} from '@whoz-oss/agentos-api-client'
import { firstValueFrom, of, Subject, throwError } from 'rxjs'
import {
  EFFECTIVE_SETTINGS_DEBOUNCE_MS,
  EffectiveSettingsQuery,
  EffectiveSettingsStateService,
} from './effective-settings-state.service'

const SETTINGS: EffectiveSettings = {
  agentName: 'Archay',
  modelAlias: 'BIG',
  apiModelName: 'claude-opus-4-5',
  effortApplies: true,
}

describe('EffectiveSettingsStateService', () => {
  let api: { getNamespaceEffectiveSettings: jest.Mock }

  function create(): EffectiveSettingsStateService {
    TestBed.configureTestingModule({
      providers: [{ provide: NamespaceEffectiveSettingsControllerService, useValue: api }],
    })
    return TestBed.inject(EffectiveSettingsStateService)
  }

  beforeEach(() => {
    api = { getNamespaceEffectiveSettings: jest.fn() }
  })

  afterEach(() => TestBed.resetTestingModule())

  describe('resolve', () => {
    it('returns what the server resolved, sending the case choices', async () => {
      api.getNamespaceEffectiveSettings.mockReturnValue(of(SETTINGS))

      const settings = await firstValueFrom(
        create().resolve({
          namespaceId: 'ns-1',
          agentName: 'Sway',
          modelName: 'BIG',
          reasoningEffort: ReasoningEffort.HIGH,
        })
      )

      expect(settings).toBe(SETTINGS)
      expect(api.getNamespaceEffectiveSettings).toHaveBeenCalledWith('ns-1', 'Sway', 'BIG', ReasoningEffort.HIGH)
    })

    it('leaves out what is null, never sending it as a string', async () => {
      api.getNamespaceEffectiveSettings.mockReturnValue(of(SETTINGS))

      await firstValueFrom(
        create().resolve({ namespaceId: 'ns-1', agentName: null, modelName: null, reasoningEffort: null })
      )

      expect(api.getNamespaceEffectiveSettings).toHaveBeenCalledWith('ns-1', undefined, undefined, undefined)
    })

    it('returns null when no model resolves', async () => {
      api.getNamespaceEffectiveSettings.mockReturnValue(of({ agentName: 'Archay', effortApplies: true }))

      expect(await firstValueFrom(create().resolve({ namespaceId: 'ns-1' }))).toBeNull()
    })

    it('returns null when the answer cannot be read', async () => {
      api.getNamespaceEffectiveSettings.mockReturnValue(throwError(() => ({ status: 500 })))

      expect(await firstValueFrom(create().resolve({ namespaceId: 'ns-1' }))).toBeNull()
    })
  })

  describe('follow', () => {
    function follow(query: ReturnType<typeof signal<EffectiveSettingsQuery | null>>) {
      const service = create()
      return TestBed.runInInjectionContext(() => service.follow(query))
    }

    it('answers null until a query has rested, then what the server resolved', fakeAsync(() => {
      api.getNamespaceEffectiveSettings.mockReturnValue(of(SETTINGS))
      const query = signal<EffectiveSettingsQuery | null>({ namespaceId: 'ns-1' })
      const settings = follow(query)

      TestBed.tick()
      expect(settings()).toBeNull()
      expect(api.getNamespaceEffectiveSettings).not.toHaveBeenCalled()

      tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)

      expect(settings()).toBe(SETTINGS)
      expect(api.getNamespaceEffectiveSettings).toHaveBeenCalledTimes(1)
    }))

    it('sends one request for a run of changes: the last one', fakeAsync(() => {
      api.getNamespaceEffectiveSettings.mockReturnValue(of(SETTINGS))
      const query = signal<EffectiveSettingsQuery | null>({ namespaceId: 'ns-1', agentName: 'S' })
      follow(query)
      TestBed.tick()

      tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS / 2)
      query.set({ namespaceId: 'ns-1', agentName: 'Sw' })
      TestBed.tick()
      tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)

      expect(api.getNamespaceEffectiveSettings).toHaveBeenCalledTimes(1)
      expect(api.getNamespaceEffectiveSettings).toHaveBeenCalledWith('ns-1', 'Sw', undefined, undefined)
    }))

    it('does not ask again for the same query', fakeAsync(() => {
      api.getNamespaceEffectiveSettings.mockReturnValue(of(SETTINGS))
      const query = signal<EffectiveSettingsQuery | null>({ namespaceId: 'ns-1', agentName: null })
      follow(query)
      TestBed.tick()
      tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)

      query.set({ namespaceId: 'ns-1', agentName: undefined })
      TestBed.tick()
      tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)

      expect(api.getNamespaceEffectiveSettings).toHaveBeenCalledTimes(1)
    }))

    it('answers null for a null query, without calling', fakeAsync(() => {
      api.getNamespaceEffectiveSettings.mockReturnValue(of(SETTINGS))
      const query = signal<EffectiveSettingsQuery | null>({ namespaceId: 'ns-1' })
      const settings = follow(query)
      TestBed.tick()
      tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)
      expect(settings()).toBe(SETTINGS)

      query.set(null)
      TestBed.tick()
      tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)

      expect(settings()).toBeNull()
      expect(api.getNamespaceEffectiveSettings).toHaveBeenCalledTimes(1)
    }))

    describe('the gap between a new query and its answer', () => {
      const A: EffectiveSettingsQuery = { namespaceId: 'ns-1', modelName: null }
      const B: EffectiveSettingsQuery = { namespaceId: 'ns-1', modelName: 'SMALL' }
      const ANSWER_A: EffectiveSettings = { ...SETTINGS, apiModelName: 'claude-opus-4-5' }
      const ANSWER_B: EffectiveSettings = { ...SETTINGS, apiModelName: 'claude-haiku-4-5' }

      it('reads null at once after a query change, through the debounce and the pending request, then the new answer', fakeAsync(() => {
        const pending = new Subject<EffectiveSettings>()
        api.getNamespaceEffectiveSettings.mockReturnValueOnce(of(ANSWER_A)).mockReturnValueOnce(pending)
        const query = signal<EffectiveSettingsQuery | null>(A)
        const settings = follow(query)
        TestBed.tick()
        tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)
        expect(settings()).toBe(ANSWER_A)

        query.set(B)
        // Read before anything ran: the old answer must not be paired with the new query.
        expect(settings()).toBeNull()

        TestBed.tick()
        tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS - 1)
        expect(settings()).toBeNull()

        tick(1)
        expect(api.getNamespaceEffectiveSettings).toHaveBeenCalledTimes(2)
        expect(settings()).toBeNull()

        pending.next(ANSWER_B)
        expect(settings()).toBe(ANSWER_B)
      }))

      it('reads null at once when the query becomes null', fakeAsync(() => {
        api.getNamespaceEffectiveSettings.mockReturnValue(of(ANSWER_A))
        const query = signal<EffectiveSettingsQuery | null>(A)
        const settings = follow(query)
        TestBed.tick()
        tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)
        expect(settings()).toBe(ANSWER_A)

        query.set(null)

        expect(settings()).toBeNull()
      }))

      it('reads null at once when the namespace changes', fakeAsync(() => {
        api.getNamespaceEffectiveSettings.mockReturnValue(of(ANSWER_A))
        const query = signal<EffectiveSettingsQuery | null>(A)
        const settings = follow(query)
        TestBed.tick()
        tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)

        query.set({ ...A, namespaceId: 'ns-2' })

        expect(settings()).toBeNull()
      }))

      it('shows an answer again for the exact query it was resolved for', fakeAsync(() => {
        api.getNamespaceEffectiveSettings.mockReturnValue(of(ANSWER_A))
        const query = signal<EffectiveSettingsQuery | null>(A)
        const settings = follow(query)
        TestBed.tick()
        tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)

        // Equal by content (null and absent are the same choice), not by identity.
        query.set({ namespaceId: 'ns-1' })

        expect(settings()).toBe(ANSWER_A)
      }))
    })

    it('drops the answer to a query that was replaced', fakeAsync(() => {
      const first = new Subject<EffectiveSettings>()
      const second = new Subject<EffectiveSettings>()
      api.getNamespaceEffectiveSettings.mockReturnValueOnce(first).mockReturnValueOnce(second)
      const query = signal<EffectiveSettingsQuery | null>({ namespaceId: 'ns-1', agentName: 'Archay' })
      const settings = follow(query)
      TestBed.tick()
      tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)

      query.set({ namespaceId: 'ns-1', agentName: 'Sway' })
      TestBed.tick()
      tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)
      first.next({ ...SETTINGS, agentName: 'Archay' })
      second.next({ ...SETTINGS, agentName: 'Sway' })

      expect(settings()?.agentName).toBe('Sway')
    }))
  })
})
