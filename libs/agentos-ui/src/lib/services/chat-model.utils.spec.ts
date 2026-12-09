import { AiModel, AiProvider, AiProviderApiTypeEnum } from '@whoz-oss/agentos-api-client'
import { modelChoices } from '../components/composer-autocomplete/model-command'
import { chatModelOptions, chatModels, isChatModel, resolveModel, withEffortSupport } from './chat-model.utils'

const model = (overrides: Partial<AiModel>): AiModel => ({
  aiProviderId: 'p-1',
  apiModelName: 'gpt-4o',
  priority: 0,
  ...overrides,
})

describe('chat model helpers', () => {
  describe('isChatModel()', () => {
    it('accepts an ordinary model', () => {
      expect(isChatModel(model({ alias: 'BIG', apiModelName: 'claude-opus' }))).toBe(true)
      expect(isChatModel(model({ apiModelName: 'gpt-4o' }))).toBe(true)
    })

    it('rejects the WHISPER alias, whatever its case', () => {
      expect(isChatModel(model({ alias: 'WHISPER' }))).toBe(false)
      expect(isChatModel(model({ alias: 'whisper' }))).toBe(false)
    })

    it('rejects a transcription API model name, even without an alias', () => {
      expect(isChatModel(model({ apiModelName: 'whisper-1' }))).toBe(false)
      expect(isChatModel(model({ apiModelName: 'openai/Whisper-1' }))).toBe(false)
    })
  })

  describe('chatModels()', () => {
    it('keeps the chat models only, in order', () => {
      const big = model({ alias: 'BIG' })
      const small = model({ alias: 'SMALL', apiModelName: 'gpt-mini' })
      const whisper = model({ alias: 'WHISPER', apiModelName: 'whisper-1' })

      expect(chatModels([big, whisper, small])).toEqual([big, small])
    })
  })

  describe('chatModelOptions()', () => {
    it('lists the aliases, then the API names no alias takes, without any transcription model', () => {
      const options = chatModelOptions([
        model({ alias: 'BIG', apiModelName: 'claude-opus' }),
        model({ apiModelName: 'claude-haiku' }),
        model({ alias: 'WHISPER', apiModelName: 'whisper-1' }),
        model({ apiModelName: 'openai/whisper-1' }),
      ])

      expect(options).toEqual([
        { value: 'BIG', label: 'BIG (claude-opus)' },
        { value: 'claude-haiku', label: 'claude-haiku' },
        { value: 'claude-opus', label: 'claude-opus' },
      ])
    })

    it('is empty when there is no chat model', () => {
      expect(chatModelOptions([model({ alias: 'WHISPER', apiModelName: 'whisper-1' })])).toEqual([])
    })
  })

  describe('resolveModel()', () => {
    it('finds a model by alias or by API model name, case-insensitively', () => {
      const big = model({ alias: 'BIG', apiModelName: 'claude-opus' })

      expect(resolveModel([big], 'big')).toBe(big)
      expect(resolveModel([big], 'CLAUDE-OPUS')).toBe(big)
      expect(resolveModel([big], 'nope')).toBeUndefined()
      expect(resolveModel([big], '  ')).toBeUndefined()
    })

    it('prefers an alias over an API model name', () => {
      const byName = model({ alias: 'OTHER', apiModelName: 'big', priority: 100 })
      const byAlias = model({ alias: 'BIG', apiModelName: 'gpt-4o', priority: 0 })

      expect(resolveModel([byName, byAlias], 'big')).toBe(byAlias)
    })

    it('prefers a namespace model over a platform one, whatever their priority', () => {
      const platform = model({ alias: 'BIG', priority: 100 })
      const namespace = model({ alias: 'BIG', priority: 0, namespaceId: 'ns-1' })

      expect(resolveModel([platform, namespace], 'BIG')).toBe(namespace)
      expect(resolveModel([namespace, platform], 'BIG')).toBe(namespace)
    })

    it('prefers the higher priority within a scope, and the first one on a tie', () => {
      const low = model({ alias: 'BIG', priority: 1 })
      const high = model({ alias: 'BIG', priority: 5 })
      const twin = model({ alias: 'BIG', priority: 5 })

      expect(resolveModel([low, high, twin], 'BIG')).toBe(high)
    })
  })

  describe('withEffortSupport()', () => {
    const providers: AiProvider[] = [
      { id: 'p-claude', name: 'Claude', apiType: AiProviderApiTypeEnum.Anthropic },
      { id: 'p-gemini', name: 'Gemini', apiType: AiProviderApiTypeEnum.Gemini },
      { id: 'p-openai', name: 'OpenAI', apiType: AiProviderApiTypeEnum.OpenAI },
    ]
    const models = [
      model({ alias: 'BIG', apiModelName: 'claude-opus', aiProviderId: 'p-claude' }),
      model({ alias: 'GEM', apiModelName: 'gemini-pro', aiProviderId: 'p-gemini' }),
      model({ alias: 'MINI', apiModelName: 'gpt-mini', aiProviderId: 'p-openai' }),
      model({ alias: 'LOST', apiModelName: 'lost', aiProviderId: 'p-unreadable' }),
    ]
    const choices = modelChoices([
      { value: 'BIG', label: 'BIG (claude-opus)' },
      { value: 'GEM', label: 'GEM (gemini-pro)' },
      { value: 'MINI', label: 'MINI (gpt-mini)' },
      { value: 'LOST', label: 'LOST (lost)' },
      { value: 'unlisted', label: 'unlisted' },
      { value: 'gpt-mini', label: 'gpt-mini' },
      { value: 'claude-opus', label: 'claude-opus' },
    ])
    const supported = (result: ReturnType<typeof withEffortSupport>) =>
      Object.fromEntries(result.map((choice) => [choice.model, choice.effortSupported]))

    it('flags the Anthropic and Gemini models, by alias or by API model name', () => {
      expect(supported(withEffortSupport(choices, models, providers))).toEqual({
        null: undefined,
        BIG: false,
        GEM: false,
        MINI: undefined,
        LOST: undefined,
        unlisted: undefined,
        'gpt-mini': undefined,
        'claude-opus': false,
      })
    })

    it('leaves the choices as they are when the providers are not known', () => {
      expect(withEffortSupport(choices, models, [])).toBe(choices)
    })

    it('does not change the choices it was given', () => {
      const before = JSON.stringify(choices)

      withEffortSupport(choices, models, providers)

      expect(JSON.stringify(choices)).toBe(before)
    })
  })
})
