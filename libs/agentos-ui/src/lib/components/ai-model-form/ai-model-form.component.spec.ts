import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, provideRouter, Router } from '@angular/router'
import {
  AiModel,
  AiModelControllerService,
  AiProvider,
  AiProviderApiTypeEnum,
  AiProviderControllerService,
} from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { AiModelFormComponent } from './ai-model-form.component'

describe('AiModelFormComponent', () => {
  let modelController: { getByIdAiModel: jest.Mock; createAiModel: jest.Mock; updateAiModel: jest.Mock }
  let navigateSpy: jest.SpyInstance
  let fixture: ComponentFixture<AiModelFormComponent>

  const provider: AiProvider = { id: 'p-1', name: 'Requesty', apiType: AiProviderApiTypeEnum.OpenAI }
  const existingModel: AiModel = {
    id: 'm-1',
    aiProviderId: 'p-1',
    namespaceId: 'ns-1',
    apiModelName: 'gpt-4o',
    alias: 'SMALL',
    priority: 0,
  } as AiModel

  function render(modelId: string | null = null): HTMLElement {
    modelController = {
      getByIdAiModel: jest.fn().mockReturnValue(of(existingModel)),
      createAiModel: jest.fn().mockReturnValue(of({})),
      updateAiModel: jest.fn().mockReturnValue(of({})),
    }
    TestBed.configureTestingModule({
      imports: [AiModelFormComponent],
      providers: [
        provideRouter([]),
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              params: { namespaceId: 'ns-1' },
              paramMap: { get: (key: string) => (key === 'modelId' ? modelId : null) },
            },
          },
        },
        { provide: AiModelControllerService, useValue: modelController },
        {
          provide: AiProviderControllerService,
          useValue: { listAiProvider: jest.fn().mockReturnValue(of([provider])) },
        },
      ],
    })
    navigateSpy = jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
    fixture = TestBed.createComponent(AiModelFormComponent)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  function type(root: HTMLElement, selector: string, value: string): void {
    const input = root.querySelector<HTMLInputElement | HTMLSelectElement>(selector)!
    input.value = value
    input.dispatchEvent(new Event(input instanceof HTMLSelectElement ? 'change' : 'input'))
    fixture.detectChanges()
  }

  function submit(root: HTMLElement): void {
    root.querySelector('form')!.dispatchEvent(new Event('submit'))
    fixture.detectChanges()
  }

  /** Fills the required fields of the create form with the given alias. */
  function fillCreateForm(root: HTMLElement, alias: string): void {
    type(root, '#model-provider', 'p-1')
    type(root, '#model-api-name', 'gpt-4o')
    type(root, '#model-alias', alias)
  }

  const aliasError = (root: HTMLElement) =>
    root.querySelector('#model-alias')?.closest('ds-form-field')?.querySelector('.ds-error')?.textContent?.trim() ??
    null

  it('explains in the Priority placeholder that it arbitrates between providers exposing the same alias', () => {
    const root = render()

    expect(root.querySelector('#model-priority')?.getAttribute('placeholder')).toBe(
      '0 — higher wins when several providers expose the same alias'
    )
  })

  describe('alias already used under the provider (HTTP 409)', () => {
    it('shows the error on the Alias field and keeps the form open on create', () => {
      const root = render()
      modelController.createAiModel.mockReturnValue(throwError(() => ({ status: 409 })))
      fillCreateForm(root, ' SMALL ')

      submit(root)

      expect(modelController.createAiModel).toHaveBeenCalledTimes(1)
      expect(aliasError(root)).toBe('Alias SMALL already exists for this provider.')
      expect(navigateSpy).not.toHaveBeenCalled()
    })

    it('removes the error as soon as the alias is edited', () => {
      const root = render()
      modelController.createAiModel.mockReturnValue(throwError(() => ({ status: 409 })))
      fillCreateForm(root, 'SMALL')
      submit(root)
      expect(aliasError(root)).not.toBeNull()

      type(root, '#model-alias', 'SMALL_2')

      expect(aliasError(root)).toBeNull()
      expect(root.querySelector<HTMLButtonElement>('button[type="submit"]')!.disabled).toBe(false)
    })

    it('shows the same error when an update is refused', () => {
      const root = render('m-1')
      modelController.updateAiModel.mockReturnValue(throwError(() => ({ status: 409 })))

      submit(root)

      expect(modelController.updateAiModel).toHaveBeenCalledWith('m-1', expect.objectContaining({ alias: 'SMALL' }))
      expect(aliasError(root)).toBe('Alias SMALL already exists for this provider.')
      expect(navigateSpy).not.toHaveBeenCalled()
    })

    it('shows no alias error for another failure', () => {
      const root = render()
      modelController.createAiModel.mockReturnValue(throwError(() => ({ status: 500 })))
      fillCreateForm(root, 'SMALL')

      submit(root)

      expect(modelController.createAiModel).toHaveBeenCalledTimes(1)
      expect(aliasError(root)).toBeNull()
      expect(navigateSpy).not.toHaveBeenCalled()
    })
  })

  it('still shows the SCREAMING_CASE error for a lowercase alias', () => {
    const root = render()

    type(root, '#model-alias', 'small')
    fixture.componentInstance['aliasControl'].markAsDirty()
    fixture.detectChanges()

    expect(aliasError(root)).toBe('The alias must be SCREAMING_UPPER_CASE (e.g. SMALL, OPENAI_BIG).')
  })

  it('navigates back after a successful create', () => {
    const root = render()
    fillCreateForm(root, 'SMALL')

    submit(root)

    expect(navigateSpy).toHaveBeenCalledWith(['/agentos', 'ns-1', 'ai-models'])
  })
})
