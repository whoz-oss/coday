import { TestBed } from '@angular/core/testing'
import {
  AiModel,
  AiModelControllerService,
  AiProvider,
  AiProviderApiTypeEnum,
  AiProviderControllerService,
} from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { AiModelStateService } from './ai-model-state.service'

const model = (aiProviderId: string): AiModel => ({ aiProviderId, apiModelName: `m-${aiProviderId}`, priority: 0 })
const provider = (id: string, apiType: AiProviderApiTypeEnum): AiProvider => ({ id, name: id, apiType })

describe('AiModelStateService.listProvidersOf()', () => {
  const getByIdsAiProvider = jest.fn()
  const listAiProvider = jest.fn()

  function service(): AiModelStateService {
    TestBed.configureTestingModule({
      providers: [
        { provide: AiModelControllerService, useValue: {} },
        { provide: AiProviderControllerService, useValue: { getByIdsAiProvider, listAiProvider } },
      ],
    })
    return TestBed.inject(AiModelStateService)
  }

  const result = (models: AiModel[]): Promise<AiProvider[]> =>
    new Promise((resolve) => service().listProvidersOf(models).subscribe(resolve))

  beforeEach(() => {
    getByIdsAiProvider.mockReset().mockReturnValue(of([]))
    listAiProvider.mockReset().mockReturnValue(of([]))
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
  })
  afterEach(() => {
    TestBed.resetTestingModule()
    jest.restoreAllMocks()
  })

  it('calls nothing when there is no model', async () => {
    expect(await result([])).toEqual([])

    expect(getByIdsAiProvider).not.toHaveBeenCalled()
    expect(listAiProvider).not.toHaveBeenCalled()
  })

  it('reads the providers by their distinct ids, and the platform ones', async () => {
    await result([model('p-1'), model('p-2'), model('p-1')])

    expect(getByIdsAiProvider).toHaveBeenCalledWith({ ids: ['p-1', 'p-2'], withRemoved: false })
    expect(listAiProvider).toHaveBeenCalledWith('none')
  })

  it('merges the two lists, once per provider', async () => {
    getByIdsAiProvider.mockReturnValue(
      of([provider('p-1', AiProviderApiTypeEnum.Anthropic), provider('p-2', AiProviderApiTypeEnum.OpenAI)])
    )
    listAiProvider.mockReturnValue(
      of([provider('p-1', AiProviderApiTypeEnum.Anthropic), provider('p-3', AiProviderApiTypeEnum.Gemini)])
    )

    const providers = await result([model('p-1'), model('p-2'), model('p-3')])

    expect(providers.map((p) => p.id).sort()).toEqual(['p-1', 'p-2', 'p-3'])
  })

  it('keeps the other list when one call is refused', async () => {
    getByIdsAiProvider.mockReturnValue(throwError(() => new Error('403')))
    listAiProvider.mockReturnValue(of([provider('p-3', AiProviderApiTypeEnum.Gemini)]))

    expect((await result([model('p-3')])).map((p) => p.id)).toEqual(['p-3'])

    getByIdsAiProvider.mockReturnValue(of([provider('p-1', AiProviderApiTypeEnum.OpenAI)]))
    listAiProvider.mockReturnValue(throwError(() => new Error('500')))
    TestBed.resetTestingModule()

    expect((await result([model('p-1')])).map((p) => p.id)).toEqual(['p-1'])
  })

  it('reads as empty when both calls are refused', async () => {
    getByIdsAiProvider.mockReturnValue(throwError(() => new Error('403')))
    listAiProvider.mockReturnValue(throwError(() => new Error('403')))

    expect(await result([model('p-1')])).toEqual([])
  })
})
