import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, provideRouter, Router } from '@angular/router'
import {
  AiModel,
  AiModelControllerService,
  AiProvider,
  AiProviderControllerService,
  ModelApi,
} from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { AiModelFormComponent } from './ai-model-form.component'

describe('AiModelFormComponent, API of the model', () => {
  const providers = [
    { id: 'openai-1', name: 'requesty', apiType: 'OpenAI' },
    { id: 'anthropic-1', name: 'anthropic', apiType: 'Anthropic' },
    { id: 'vllm-1', name: 'local', apiType: 'vLLM' },
  ] as AiProvider[]

  let models: { getByIdAiModel: jest.Mock; createAiModel: jest.Mock; updateAiModel: jest.Mock }
  let fixture: ComponentFixture<AiModelFormComponent>
  let root: HTMLElement

  function render(stored?: Partial<AiModel>): void {
    const model = {
      id: 'model-1',
      aiProviderId: 'openai-1',
      apiModelName: 'openai/gpt-6-astra',
      priority: 0,
      ...stored,
    }
    models = {
      getByIdAiModel: jest.fn().mockReturnValue(of(model)),
      createAiModel: jest.fn().mockReturnValue(of({})),
      updateAiModel: jest.fn().mockReturnValue(of({})),
    }
    TestBed.configureTestingModule({
      imports: [AiModelFormComponent],
      providers: [
        provideRouter([]),
        {
          provide: ActivatedRoute,
          useValue: { snapshot: { params: {}, paramMap: { get: () => (stored ? 'model-1' : null) } } },
        },
        { provide: AiModelControllerService, useValue: models },
        { provide: AiProviderControllerService, useValue: { listAiProvider: () => of(providers) } },
      ],
    })
    jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
    fixture = TestBed.createComponent(AiModelFormComponent)
    fixture.detectChanges()
    root = fixture.nativeElement as HTMLElement
  }

  const apiSelect = () => root.querySelector<HTMLSelectElement>('#model-api')!
  const selected = (select: HTMLSelectElement) => select.selectedOptions[0]?.textContent?.trim()
  const warning = () => root.querySelector('.ds-hint--warning')?.textContent?.trim()

  function choose(selector: string, label: string): void {
    const select = root.querySelector<HTMLSelectElement>(selector)!
    select.selectedIndex = Array.from(select.options).findIndex((option) => option.textContent?.includes(label))
    select.dispatchEvent(new Event('change'))
    fixture.detectChanges()
  }

  function submit(): void {
    root.querySelector('form')!.dispatchEvent(new Event('submit'))
  }

  it('is Auto by default, explains it, and is left out of the payload', () => {
    render()
    const input = root.querySelector<HTMLInputElement>('#model-api-name')!
    input.value = 'openai/gpt-6-astra'
    input.dispatchEvent(new Event('input'))
    choose('#model-provider', 'requesty')

    expect(Array.from(apiSelect().options).map((o) => o.textContent?.trim())).toEqual([
      'Auto',
      'Chat completions',
      'Responses',
      'Messages',
    ])
    expect(selected(apiSelect())).toBe('Auto')
    expect(root.textContent).toContain('Auto uses Messages for Claude models via Requesty')
    expect(warning()).toBeUndefined()

    submit()
    expect(models.createAiModel.mock.calls[0][0].api).toBeUndefined()
  })

  it('warns while an API is chosen, and saves it', () => {
    render({})
    choose('#model-api', 'Responses')
    expect(warning()).toBe('Check that your provider supports this API for this model.')

    choose('#model-api', 'Auto')
    expect(warning()).toBeUndefined()

    choose('#model-api', 'Chat completions')
    submit()
    expect(models.updateAiModel).toHaveBeenCalledWith(
      'model-1',
      expect.objectContaining({ api: ModelApi.CHAT_COMPLETIONS })
    )
  })

  it('shows the stored API, and going back to Auto drops it from the payload', () => {
    render({ api: ModelApi.RESPONSES })
    expect(selected(apiSelect())).toBe('Responses')

    choose('#model-api', 'Auto')
    submit()
    // What is sent: the backend clears a field that is absent.
    expect(JSON.parse(JSON.stringify(models.updateAiModel.mock.calls[0][1]))).not.toHaveProperty('api')
  })

  it.each(['anthropic', 'local'])('clears and disables the choice for the %s provider', (name) => {
    render()
    choose('#model-provider', 'requesty')
    choose('#model-api', 'Responses')

    choose('#model-provider', name)
    expect(apiSelect().disabled).toBe(true)
    expect(selected(apiSelect())).toBe('Auto')
    expect(warning()).toBeUndefined()
    expect(root.textContent).toContain('Only providers of type OpenAI offer a choice of API.')

    choose('#model-provider', 'requesty')
    expect(apiSelect().disabled).toBe(false)
  })
})
