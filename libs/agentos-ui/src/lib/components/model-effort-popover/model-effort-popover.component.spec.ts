import { ComponentRef } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ReasoningEffort } from '@whoz-oss/agentos-api-client'
import { modelChoices } from '../composer-autocomplete/model-command'
import { ModelEffortPopoverComponent } from './model-effort-popover.component'

const CHOICES = modelChoices([
  { value: 'BIG', label: 'BIG (claude-opus)' },
  { value: 'SMALL', label: 'SMALL (claude-haiku)' },
  { value: 'gpt-4o', label: 'gpt-4o' },
  { value: 'gpt-mini', label: 'gpt-mini' },
  { value: 'o3', label: 'o3' },
])

interface Inputs {
  model?: string | null
  effort?: ReasoningEffort | null
  displayedEffort?: ReasoningEffort | null
  recent?: string[]
  effortDisabled?: boolean
  models?: typeof CHOICES
}

describe('ModelEffortPopoverComponent', () => {
  function render(inputs: Inputs = {}) {
    const fixture = TestBed.createComponent(ModelEffortPopoverComponent)
    fixture.componentRef.setInput('idPrefix', 'pop')
    fixture.componentRef.setInput('models', inputs.models ?? CHOICES)
    fixture.componentRef.setInput('model', inputs.model ?? null)
    fixture.componentRef.setInput('effort', inputs.effort ?? null)
    if (inputs.displayedEffort !== undefined) fixture.componentRef.setInput('displayedEffort', inputs.displayedEffort)
    fixture.componentRef.setInput('recent', inputs.recent ?? [])
    fixture.componentRef.setInput('effortDisabled', inputs.effortDisabled ?? false)
    const efforts: (ReasoningEffort | null)[] = []
    const models: (string | null)[] = []
    fixture.componentInstance.effortChange.subscribe((effort) => efforts.push(effort))
    fixture.componentInstance.modelChange.subscribe((model) => models.push(model))
    fixture.detectChanges()
    const host = fixture.nativeElement as HTMLElement
    const search = () => host.querySelector<HTMLInputElement>('input[role="combobox"]')!
    const options = () => Array.from(host.querySelectorAll<HTMLElement>('[role="option"]'))
    return {
      ref: fixture.componentRef as ComponentRef<ModelEffortPopoverComponent>,
      fixture,
      host,
      efforts,
      models,
      search,
      options,
      labels: () => options().map((o) => o.querySelector('.ds-option-list__label')?.textContent?.trim()),
      groups: () => Array.from(host.querySelectorAll('.ds-option-list__group')).map((g) => g.textContent?.trim()),
      activeIndex: () => options().findIndex((o) => o.classList.contains('ds-option-list__item--active')),
      reset: () => host.querySelector<HTMLButtonElement>('ds-icon-button button')!,
      slider: () => host.querySelector<HTMLElement>('[role="slider"]')!,
      type: (text: string) => {
        const field = search()
        field.value = text
        field.dispatchEvent(new Event('input', { bubbles: true }))
        fixture.detectChanges()
      },
      press: (name: string) => {
        const event = new KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true })
        search().dispatchEvent(event)
        fixture.detectChanges()
        return event
      },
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

  describe('search field', () => {
    it('has the focus when it opens', () => {
      const { search } = render()

      expect(document.activeElement).toBe(search())
    })

    it('is empty, with the model in use as placeholder, and `Default` when there is none', () => {
      const set = render({ model: 'BIG' })
      expect(set.search().value).toBe('')
      expect(set.search().placeholder).toBe('BIG')
      TestBed.resetTestingModule()

      const unset = render()
      expect(unset.search().placeholder).toBe('Default')
    })

    it('is a combobox over the listbox, naming the active option', () => {
      const { search, host } = render()

      expect(search().getAttribute('aria-controls')).toBe('pop-models-listbox')
      expect(host.querySelector('[role="listbox"]')!.id).toBe('pop-models-listbox')
      expect(search().getAttribute('aria-activedescendant')).toMatch(/^pop-models-option-\d+$/)
    })

    it('focuses the slider instead when there is no model to choose from', () => {
      const { slider } = render({ models: [] })

      expect(document.activeElement).toBe(slider())
    })
  })

  describe('model list', () => {
    it('lists Default first, with its description, then the models, without any header when nothing is recent', () => {
      const { labels, options, groups } = render()

      expect(labels()).toEqual(['Default', 'BIG', 'SMALL', 'gpt-4o', 'gpt-mini', 'o3'])
      expect(options()[0]!.textContent).toContain('Recommended set of models')
      expect(options()[1]!.textContent).toContain('claude-opus')
      expect(groups()).toEqual([])
    })

    it('puts the checkmark on the model in use, case-insensitively, and on Default when there is none', () => {
      const named = render({ model: 'big' })
      expect(named.options().map((o) => o.querySelector('.ds-option-list__check') !== null)).toEqual([
        false,
        true,
        false,
        false,
        false,
        false,
      ])
      TestBed.resetTestingModule()

      const unset = render()
      expect(unset.options()[0]!.querySelector('.ds-option-list__check')).not.toBeNull()
    })

    it('does not make the model in use the active option on opening', () => {
      const named = render({ model: 'BIG' })
      expect(named.activeIndex()).toBe(0)
      TestBed.resetTestingModule()

      const none = render()
      expect(none.activeIndex()).toBe(1)
    })

    it('says what the listbox is, and puts no "No model matches" while there are models', () => {
      const { host } = render()

      expect(host.querySelector('[role="listbox"]')?.getAttribute('aria-label')).toBe('AI model')
      expect(host.querySelector('.model-effort__empty')).toBeNull()
    })
  })

  describe('recent models', () => {
    it('shows them first, most recent first, under their header, the others under theirs', () => {
      const { labels, groups } = render({ recent: ['o3', 'BIG'] })

      expect(groups()).toEqual(['Recent', 'Other models'])
      expect(labels()).toEqual(['o3', 'BIG', 'Default', 'SMALL', 'gpt-4o', 'gpt-mini'])
    })

    it('leaves the model in use out, keeps it in the other models with its checkmark', () => {
      const { labels, options } = render({ model: 'o3', recent: ['o3', 'BIG'] })

      expect(labels()).toEqual(['BIG', 'Default', 'SMALL', 'gpt-4o', 'gpt-mini', 'o3'])
      expect(options()[5]!.querySelector('.ds-option-list__check')).not.toBeNull()
    })

    it('shows three at most, and drops the names that are no choice any more', () => {
      const { labels } = render({ recent: ['gone', 'o3', 'big', 'gpt-4o', 'SMALL'] })

      expect(labels().slice(0, 4)).toEqual(['o3', 'BIG', 'gpt-4o', 'Default'])
    })

    it('makes the first recent model the active one, the model in use being no recent', () => {
      const { activeIndex } = render({ model: 'BIG', recent: ['BIG', 'SMALL'] })

      expect(activeIndex()).toBe(0)
    })

    it('hides them while the field holds text', () => {
      const { type, groups, labels } = render({ recent: ['o3', 'BIG'] })

      type('o')

      expect(groups()).toEqual(['Results'])
      expect(labels()).toEqual(['o3', 'BIG', 'gpt-4o'])
    })
  })

  describe('typing', () => {
    it('filters on the label and on the API model name, case-insensitively, the first match active', () => {
      const { type, labels, activeIndex } = render({ model: 'SMALL' })

      type('OP')

      expect(labels()).toEqual(['BIG'])
      expect(activeIndex()).toBe(0)
    })

    it('puts the labels that start with the text before the others', () => {
      const { type, labels } = render()

      type('o')

      expect(labels()).toEqual(['o3', 'BIG', 'gpt-4o'])
    })

    it('shows the full list again when the field is emptied', () => {
      const { type, labels } = render()

      type('op')
      type('')

      expect(labels()).toHaveLength(6)
    })

    it('says that no model matches, and leaves Enter without effect', () => {
      const { type, press, host, options, models, search } = render()

      type('zzz')
      const enter = press('Enter')

      expect(host.querySelector('.model-effort__empty')?.textContent).toContain('No model matches')
      expect(host.querySelector('[role="status"]')).not.toBeNull()
      expect(options()).toHaveLength(0)
      expect(models).toEqual([])
      expect(enter.defaultPrevented).toBe(true)
      expect(search().hasAttribute('aria-activedescendant')).toBe(false)
    })
  })

  describe('keyboard in the field', () => {
    it('picks the first match with Enter', () => {
      const { type, press, models } = render()

      type('op')
      const enter = press('Enter')

      expect(models).toEqual(['BIG'])
      expect(enter.defaultPrevented).toBe(true)
    })

    it('picks the pre-selected option with Enter, Default included', () => {
      const { press, models } = render({ model: 'BIG', recent: [] })

      press('Enter')

      expect(models).toEqual([null])
    })

    it('moves the active option with the arrows, Home and End, and keeps the focus in the field', () => {
      const { press, activeIndex, search } = render()
      expect(activeIndex()).toBe(1)

      expect(press('ArrowDown').defaultPrevented).toBe(true)
      expect(activeIndex()).toBe(2)
      press('ArrowUp')
      press('ArrowUp')
      expect(activeIndex()).toBe(0)
      press('End')
      expect(activeIndex()).toBe(5)
      press('Home')
      expect(activeIndex()).toBe(0)
      expect(document.activeElement).toBe(search())
      expect(search().getAttribute('aria-activedescendant')).toBe('pop-models-option-0')
    })

    it('picks the option moved to', () => {
      const { press, models } = render()

      press('ArrowDown')
      press('Enter')

      expect(models).toEqual(['SMALL'])
    })

    it('leaves Tab and Escape to the browser and to the host', () => {
      const { press, models } = render()

      expect(press('Tab').defaultPrevented).toBe(false)
      expect(press('Escape').defaultPrevented).toBe(false)
      expect(models).toEqual([])
    })

    it('keeps the active option when the list takes the focus (Tab), the list being driven by the same state', () => {
      const { press, host, activeIndex } = render()
      press('ArrowDown')

      host.querySelector<HTMLElement>('[role="listbox"]')!.focus()

      expect(activeIndex()).toBe(2)
    })
  })

  it('emits the model whose option is clicked, and null for Default', () => {
    const { options, models } = render({ model: 'BIG' })

    options()[2]!.click()
    options()[0]!.click()

    expect(models).toEqual(['SMALL', null])
  })

  describe('effort', () => {
    it('has a slider of the six levels in order, unset while no effort is chosen', () => {
      const { host, slider } = render()

      expect(slider().getAttribute('aria-valuemax')).toBe('5')
      expect(slider().hasAttribute('aria-valuenow')).toBe(false)
      expect(slider().getAttribute('aria-valuetext')).toBe('default')
      expect(host.querySelectorAll('.ds-slider__dot')).toHaveLength(6)
      expect(host.querySelector('.model-effort__scale')?.textContent).toContain('none')
      expect(host.querySelector('.model-effort__scale')?.textContent).toContain('max')
    })

    it('names the effort in use', () => {
      const unset = render()
      expect(unset.host.querySelector('.model-effort__level')?.textContent?.trim()).toBe('default')
      TestBed.resetTestingModule()

      const set = render({ effort: ReasoningEffort.XHIGH })
      expect(set.host.querySelector('.model-effort__level')?.textContent?.trim()).toBe('xhigh')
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

    it('stays usable while typing', () => {
      const { type, slider, efforts, fixture } = render({ effort: ReasoningEffort.MEDIUM })

      type('op')
      slider().dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowLeft', bubbles: true, cancelable: true }))
      fixture.detectChanges()

      expect(efforts).toEqual([ReasoningEffort.LOW])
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

    describe('displayed effort (inherited)', () => {
      const key = (name: string) => new KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true })

      it('shows the displayed level on the header and the slider while the case has none, and emits nothing', () => {
        const { host, slider, reset, efforts } = render({ effort: null, displayedEffort: ReasoningEffort.MEDIUM })

        expect(host.querySelector('.model-effort__level')?.textContent?.trim()).toBe('medium')
        expect(slider().getAttribute('aria-valuenow')).toBe('2')
        expect(slider().getAttribute('aria-valuetext')).toBe('medium')
        expect(host.querySelectorAll('.ds-slider__thumb')).toHaveLength(1)
        expect(reset().disabled).toBe(true)
        expect(efforts).toEqual([])
      })

      it('starts the keyboard from the displayed level', () => {
        const up = render({ effort: null, displayedEffort: ReasoningEffort.MEDIUM })
        up.slider().dispatchEvent(key('ArrowRight'))
        up.fixture.detectChanges()
        expect(up.efforts).toEqual([ReasoningEffort.HIGH])
        TestBed.resetTestingModule()

        const down = render({ effort: null, displayedEffort: ReasoningEffort.MEDIUM })
        down.slider().dispatchEvent(key('ArrowLeft'))
        down.fixture.detectChanges()
        expect(down.efforts).toEqual([ReasoningEffort.LOW])
      })

      it('shows the case effort, with the reset enabled, when it is the displayed one', () => {
        const { host, slider, reset } = render({ effort: ReasoningEffort.HIGH, displayedEffort: ReasoningEffort.HIGH })

        expect(host.querySelector('.model-effort__level')?.textContent?.trim()).toBe('high')
        expect(slider().getAttribute('aria-valuenow')).toBe('3')
        expect(reset().disabled).toBe(false)
      })

      it('keeps the current display (default, empty slider) when the displayed level is null', () => {
        const { host, slider } = render({ effort: null, displayedEffort: null })

        expect(host.querySelector('.model-effort__level')?.textContent?.trim()).toBe('default')
        expect(slider().hasAttribute('aria-valuenow')).toBe(false)
      })
    })

    it('greys out the slider, skips it for Tab and disables the reset when the effort does not apply', () => {
      const { slider, reset, host, efforts, fixture } = render({
        effort: ReasoningEffort.LOW,
        effortDisabled: true,
      })

      expect(slider().getAttribute('aria-disabled')).toBe('true')
      expect(slider().getAttribute('tabindex')).toBe('-1')
      expect(reset().disabled).toBe(true)
      expect(host.querySelector('.model-effort__effort--disabled')).not.toBeNull()
      slider().dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', bubbles: true, cancelable: true }))
      fixture.detectChanges()
      expect(efforts).toEqual([])
    })

    it('keeps the slider enabled when the effort applies', () => {
      const { slider, host } = render()

      expect(slider().getAttribute('tabindex')).toBe('0')
      expect(slider().hasAttribute('aria-disabled')).toBe(false)
      expect(host.querySelector('.model-effort__effort--disabled')).toBeNull()
    })

    it('no longer says that the effort is not applied to Anthropic and Gemini models', () => {
      const { host } = render()

      expect(host.querySelector('.model-effort__note')).toBeNull()
      expect(host.textContent).not.toContain('Anthropic')
    })
  })

  it('has the field, then the list, then the slider and the reset, in the order of the Tab key', () => {
    const { host } = render()

    const stops = Array.from(
      host.querySelectorAll<HTMLElement>(
        'input[role="combobox"], [role="listbox"], [role="slider"], ds-icon-button button'
      )
    ).map((el) => el.getAttribute('role') ?? el.tagName.toLowerCase())

    expect(stops).toEqual(['combobox', 'listbox', 'slider', 'button'])
  })
})
