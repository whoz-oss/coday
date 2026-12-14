import { TestBed } from '@angular/core/testing'
import { ModelApi } from '@whoz-oss/agentos-api-client'
import { AiModelItemComponent } from './ai-model-item.component'

describe('AiModelItemComponent', () => {
  it('names the API of the model only when it is not Auto', () => {
    const fixture = TestBed.createComponent(AiModelItemComponent)
    const model = { aiProviderId: 'p', apiModelName: 'gpt-6-astra', priority: 0 }
    const params = () => fixture.nativeElement.querySelector('.ai-model-item__params').textContent

    fixture.componentRef.setInput('model', { ...model, api: ModelApi.CHAT_COMPLETIONS })
    fixture.detectChanges()
    expect(params()).toContain('API: Chat completions')

    fixture.componentRef.setInput('model', model)
    fixture.detectChanges()
    expect(params()).not.toContain('API')
  })
})
