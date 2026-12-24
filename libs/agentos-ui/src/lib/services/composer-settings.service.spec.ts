import { TestBed } from '@angular/core/testing'
import { ReasoningEffort } from '@whoz-oss/agentos-api-client'
import { COMPOSER_SETTINGS_KEY_PREFIX, ComposerSettingsService, toMessageSettings } from './composer-settings.service'

describe('ComposerSettingsService', () => {
  let service: ComposerSettingsService

  beforeEach(() => {
    localStorage.clear()
    service = TestBed.inject(ComposerSettingsService)
  })

  afterEach(() => {
    jest.restoreAllMocks()
    localStorage.clear()
  })

  it('returns null when nothing is stored', () => {
    expect(service.load('c-1')).toBeNull()
  })

  it('returns the saved choice', () => {
    service.save('c-1', { modelName: 'BIG', reasoningEffort: ReasoningEffort.HIGH })

    expect(service.load('c-1')).toEqual({ modelName: 'BIG', reasoningEffort: ReasoningEffort.HIGH })
  })

  it('keeps a choice of one field only', () => {
    service.save('c-1', { modelName: null, reasoningEffort: ReasoningEffort.LOW })

    expect(service.load('c-1')).toEqual({ modelName: null, reasoningEffort: ReasoningEffort.LOW })
  })

  it('removes the entry when neither field is chosen', () => {
    service.save('c-1', { modelName: 'BIG', reasoningEffort: null })

    service.save('c-1', { modelName: null, reasoningEffort: null })

    expect(localStorage.getItem(COMPOSER_SETTINGS_KEY_PREFIX + 'c-1')).toBeNull()
    expect(service.load('c-1')).toBeNull()
  })

  it('clears the choice', () => {
    service.save('c-1', { modelName: 'BIG', reasoningEffort: null })

    service.clear('c-1')

    expect(service.load('c-1')).toBeNull()
  })

  it('keeps the choices of two cases independent', () => {
    service.save('c-1', { modelName: 'BIG', reasoningEffort: null })
    service.save('c-2', { modelName: 'SMALL', reasoningEffort: null })

    service.clear('c-1')

    expect(service.load('c-1')).toBeNull()
    expect(service.load('c-2')?.modelName).toBe('SMALL')
  })

  it.each(['not json', '42', 'null', '{"modelName": 3}', '{"reasoningEffort": "TURBO"}'])(
    'ignores the unreadable value %p',
    (raw) => {
      localStorage.setItem(COMPOSER_SETTINGS_KEY_PREFIX + 'c-1', raw)

      expect(service.load('c-1')).toBeNull()
    }
  )

  it('drops an unknown effort but keeps the model next to it', () => {
    localStorage.setItem(
      COMPOSER_SETTINGS_KEY_PREFIX + 'c-1',
      JSON.stringify({ modelName: 'BIG', reasoningEffort: 'TURBO' })
    )

    expect(service.load('c-1')).toEqual({ modelName: 'BIG', reasoningEffort: null })
  })

  it.each([null, undefined, ''])('does nothing for the case id %p', (caseId) => {
    service.save(caseId, { modelName: 'BIG', reasoningEffort: null })
    service.clear(caseId)

    expect(service.load(caseId)).toBeNull()
    expect(localStorage.length).toBe(0)
  })

  it('ignores a storage that throws', () => {
    jest.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('denied')
    })
    jest.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('quota')
    })
    jest.spyOn(Storage.prototype, 'removeItem').mockImplementation(() => {
      throw new Error('denied')
    })

    expect(() => service.save('c-1', { modelName: 'BIG', reasoningEffort: null })).not.toThrow()
    expect(() => service.save('c-1', { modelName: null, reasoningEffort: null })).not.toThrow()
    expect(() => service.clear('c-1')).not.toThrow()
    expect(service.load('c-1')).toBeNull()
  })
})

describe('toMessageSettings', () => {
  it('keeps only the chosen fields', () => {
    expect(toMessageSettings({ modelName: 'BIG', reasoningEffort: null })).toEqual({ modelName: 'BIG' })
    expect(toMessageSettings({ modelName: null, reasoningEffort: ReasoningEffort.MAX })).toEqual({
      reasoningEffort: ReasoningEffort.MAX,
    })
  })

  it('is empty without a choice', () => {
    expect(toMessageSettings(null)).toEqual({})
    expect(toMessageSettings(undefined)).toEqual({})
    expect(toMessageSettings({ modelName: null, reasoningEffort: null })).toEqual({})
  })
})
