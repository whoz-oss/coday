import { ComponentRef } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ReasoningEffort } from '@whoz-oss/agentos-api-client'
import { modelChoices } from '../composer-autocomplete/model-command'
import { ModelEffortPopoverComponent } from './model-effort-popover.component'

const CHOICES = modelChoices([
  { value: 'BIG', label: 'BIG (claude-opus)' },
  { value: 'SMALL', label: 'SMALL (claude-haiku)' },
])

describe('ModelEffortPopoverComponent', () => {
  function render(inputs: { model?: string | null; effort?: ReasoningEffort | null } = {}) {
    const fixture = TestBed.createComponent(ModelEffortPopoverComponent)
    fixture.componentRef.setInput('idPrefix', 'pop')
    fixture.componentRef.setInput('models', CHOICES)
    fixture.componentRef.setInput('model', inputs.model ?? null)
    fixture.componentRef.setInput('effort', inputs.effort ?? null)
    const efforts: (ReasoningEffort | null)[] = []
    const models: (string | null)[] = []
    fixture.componentInstance.effortChange.subscribe((effort) => efforts.push(effort))
    fixture.componentInstance.modelChange.subscribe((model) => models.push(model))
    fixture.detectChanges()
    const host = fixture.nativeElement as HTMLElement
    return {
      ref: fixture.componentRef as ComponentRef<ModelEffortPopoverComponent>,
      fixture,
      host,
      efforts,
      models,
      title: () => host.querySelector('.model-effort__title')?.textContent?.trim(),
      subtitle: () => host.querySelector<HTMLButtonElement>('.model-effort__model')!,
      reset: () => host.querySelector<HTMLButtonElement>('ds-icon-button button')!,
      slider: () => host.querySelector<HTMLElement>('[role="slider"]')!,
      options: () => Array.from(host.querySelectorAll<HTMLElement>('[role="option"]')),
    }
  }

  beforeAll(() => {
    // jsdom has no layout: scrolling the active option into view is a no-op there.
    Element.prototype.scrollIntoView = jest.fn()
  })
  afterEach(() => TestBed.resetTestingModule())

  it('is a dialog named after what it sets, with the id built from its prefix', () => {
    const { host } = render()

    const dialog = host.querySelector('[role="dialog"]')!
    expect(dialog.getAttribute('aria-label')).toBe('Model and reasoning effort')
    expect(dialog.id).toBe('pop-dialog')
  })

  it('titles the effort in use, and says `default` and `Default` when nothing is chosen', () => {
    const unset = render()
    expect(unset.title()).toBe('default')
    expect(unset.subtitle().textContent).toContain('Default')
    TestBed.resetTestingModule()

    const set = render({ model: 'BIG', effort: ReasoningEffort.XHIGH })
    expect(set.title()).toBe('xhigh')
    expect(set.subtitle().textContent).toContain('BIG')
    expect(set.subtitle().getAttribute('aria-label')).toBe('AI model: BIG. Change the model')
  })

  it('has a slider of the six levels in order, unset while no effort is chosen', () => {
    const { host, slider } = render()

    expect(slider().getAttribute('aria-valuemax')).toBe('5')
    expect(slider().hasAttribute('aria-valuenow')).toBe(false)
    expect(slider().getAttribute('aria-valuetext')).toBe('default')
    expect(host.querySelectorAll('.ds-slider__dot')).toHaveLength(6)
    expect(host.querySelector('.model-effort__scale')?.textContent).toContain('none')
    expect(host.querySelector('.model-effort__scale')?.textContent).toContain('max')
  })

  it('puts the slider on the level in use, with its label as the value text', () => {
    const { slider } = render({ effort: ReasoningEffort.HIGH })

    expect(slider().getAttribute('aria-valuenow')).toBe('3')
    expect(slider().getAttribute('aria-valuetext')).toBe('high')
  })

  it('emits the next level when the slider moves', () => {
    const { slider, efforts, fixture } = render({ effort: ReasoningEffort.MEDIUM })

    slider().dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', bubbles: true, cancelable: true }))
    fixture.detectChanges()

    expect(efforts).toEqual([ReasoningEffort.HIGH])
  })

  it('puts the focus on the slider when it opens', () => {
    const { slider } = render()

    expect(document.activeElement).toBe(slider())
  })

  it('resets the effort with null, and has nothing to reset while none is set', () => {
    const set = render({ effort: ReasoningEffort.LOW })
    expect(set.reset().disabled).toBe(false)
    set.reset().click()
    expect(set.efforts).toEqual([null])
    TestBed.resetTestingModule()

    const unset = render()
    expect(unset.reset().disabled).toBe(true)
    unset.reset().click()
    expect(unset.efforts).toEqual([])
  })

  it('says that the effort is not applied to Anthropic and Gemini models', () => {
    const { host } = render()

    expect(host.querySelector('.model-effort__note')?.textContent).toContain('Anthropic and Gemini')
  })

  describe('models', () => {
    const open = (rendered: ReturnType<typeof render>): void => {
      rendered.subtitle().click()
      rendered.fixture.detectChanges()
    }

    it('opens the list from the subtitle, with its header, and hides the slider', () => {
      const rendered = render()

      open(rendered)

      expect(rendered.host.querySelector('.model-effort__models-title')?.textContent).toContain('Select a model')
      expect(rendered.host.querySelector('[role="listbox"]')?.getAttribute('aria-label')).toBe('AI model')
      expect(rendered.slider()).toBeNull()
      expect(rendered.ref.instance.view()).toBe('models')
      expect(document.activeElement).toBe(rendered.host.querySelector('[role="listbox"]'))
    })

    it('lists Default first, with its subtitle, then the models', () => {
      const rendered = render()
      open(rendered)

      const options = rendered.options()

      expect(options.map((o) => o.querySelector('.ds-option-list__label')?.textContent?.trim())).toEqual([
        'Default',
        'BIG',
        'SMALL',
      ])
      expect(options[0]!.textContent).toContain('Recommended set of models')
      expect(options[1]!.textContent).toContain('claude-opus')
    })

    it('puts the checkmark on the model in use, case-insensitively, and on Default when there is none', () => {
      const named = render({ model: 'big' })
      open(named)
      expect(named.options().map((o) => o.querySelector('.ds-option-list__check') !== null)).toEqual([
        false,
        true,
        false,
      ])
      TestBed.resetTestingModule()

      const unset = render()
      open(unset)
      expect(unset.options().map((o) => o.querySelector('.ds-option-list__check') !== null)).toEqual([
        true,
        false,
        false,
      ])
    })

    it('emits the model picked, goes back to the slider and focuses the subtitle', () => {
      const rendered = render({ model: 'BIG' })
      open(rendered)

      rendered.options()[2]!.click()
      rendered.fixture.detectChanges()

      expect(rendered.models).toEqual(['SMALL'])
      expect(rendered.ref.instance.view()).toBe('effort')
      expect(rendered.slider()).not.toBeNull()
      expect(document.activeElement).toBe(rendered.subtitle())
    })

    it('emits null for Default', () => {
      const rendered = render({ model: 'BIG' })
      open(rendered)

      rendered.options()[0]!.click()

      expect(rendered.models).toEqual([null])
    })

    it('goes back with the back button, and with back(), changing nothing', () => {
      const rendered = render()
      open(rendered)

      rendered.host.querySelector<HTMLButtonElement>('.model-effort__models-head button')!.click()
      rendered.fixture.detectChanges()
      expect(rendered.ref.instance.view()).toBe('effort')
      expect(document.activeElement).toBe(rendered.subtitle())

      open(rendered)
      rendered.ref.instance.back()
      rendered.fixture.detectChanges()
      expect(rendered.ref.instance.view()).toBe('effort')
      expect(rendered.models).toEqual([])
    })
  })
})
