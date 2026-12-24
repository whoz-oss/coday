import { ApplicationRef, ComponentRef } from '@angular/core'
import { fakeAsync, flush, TestBed, tick } from '@angular/core/testing'
import { EffectiveSettings, ReasoningEffort } from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { AgentStateService } from '../../services/agent-state.service'
import { PromptStateService } from '../../services/prompt-state.service'
import { RECENT_MODELS_KEY } from '../../services/recent-models.service'
import { ComposerAutocompleteService } from '../composer-autocomplete/composer-autocomplete.service'
import { EffortOption } from '../composer-autocomplete/effort-command'
import { ModelChoice, modelChoices } from '../composer-autocomplete/model-command'
import { CaseSettingsComponent, EFFORT_COMMIT_DELAY_MS } from './case-settings.component'

const CHOICES = modelChoices([
  { value: 'BIG', label: 'BIG (claude-opus)' },
  { value: 'SMALL', label: 'SMALL (claude-haiku)' },
])

/** The choices as a host with provider knowledge gives them: BIG is an Anthropic model, which takes no effort. */
const CHOICES_WITH_PROVIDERS: ModelChoice[] = CHOICES.map((choice) =>
  choice.model === 'BIG' ? { ...choice, effortSupported: false } : choice
)

interface Rendered {
  ref: ComponentRef<CaseSettingsComponent>
  host: HTMLElement
  autocomplete: ComposerAutocompleteService
  models: ModelChoice[]
  efforts: EffortOption[]
  /** Runs a change detection and the after-render hooks (the focus moves there). */
  settle: () => void
}

describe('CaseSettingsComponent', () => {
  function render(
    inputs: {
      model?: string | null
      effort?: ReasoningEffort | null
      disabled?: boolean
      disabledHint?: string | null
      choices?: ModelChoice[]
    } = {},
    gates: { effort?: () => boolean; model?: () => boolean } = {}
  ): Rendered {
    TestBed.configureTestingModule({
      providers: [
        ComposerAutocompleteService,
        { provide: PromptStateService, useValue: { listEffective: jest.fn().mockReturnValue(of([])) } },
        { provide: AgentStateService, useValue: { listEffective: jest.fn().mockReturnValue(of([])) } },
      ],
    })
    const autocomplete = TestBed.inject(ComposerAutocompleteService)
    autocomplete.enableModelCommand(gates.model ?? (() => true), () => inputs.choices ?? CHOICES)
    autocomplete.enableEffortCommand(gates.effort ?? (() => true))
    const fixture = TestBed.createComponent(CaseSettingsComponent)
    fixture.componentRef.setInput('model', inputs.model ?? null)
    fixture.componentRef.setInput('effort', inputs.effort ?? null)
    fixture.componentRef.setInput('disabled', inputs.disabled ?? false)
    fixture.componentRef.setInput('disabledHint', inputs.disabledHint ?? null)
    const models: ModelChoice[] = []
    const efforts: EffortOption[] = []
    fixture.componentInstance.modelSelected.subscribe((choice) => models.push(choice))
    fixture.componentInstance.effortSelected.subscribe((option) => efforts.push(option))
    fixture.detectChanges()
    const settle = (): void => {
      fixture.detectChanges()
      TestBed.inject(ApplicationRef).tick()
      fixture.detectChanges()
    }
    return {
      ref: fixture.componentRef,
      host: fixture.nativeElement as HTMLElement,
      autocomplete,
      models,
      efforts,
      settle,
    }
  }

  const chip = (host: HTMLElement): HTMLButtonElement =>
    host.querySelector<HTMLButtonElement>('.case-settings__chip--settings')!
  const chipText = (host: HTMLElement): string =>
    chip(host).querySelector('.case-settings__chip-value')?.textContent?.trim() ?? ''
  const popover = (host: HTMLElement): HTMLElement | null => host.querySelector('agentos-model-effort-popover')
  const slider = (host: HTMLElement): HTMLElement => host.querySelector<HTMLElement>('[role="slider"]')!
  const search = (host: HTMLElement): HTMLInputElement =>
    host.querySelector<HTMLInputElement>('agentos-model-effort-popover input[role="combobox"]')!
  const options = (host: HTMLElement): HTMLElement[] =>
    Array.from(host.querySelectorAll<HTMLElement>('agentos-model-effort-popover [role="option"]'))

  const openByClick = (rendered: Rendered): void => {
    chip(rendered.host).click()
    rendered.settle()
  }
  const keydown = (target: EventTarget, name: string, init: KeyboardEventInit = {}): KeyboardEvent => {
    const event = new KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true, ...init })
    target.dispatchEvent(event)
    return event
  }
  const pointerDown = (target: EventTarget): void => {
    target.dispatchEvent(new MouseEvent('pointerdown', { bubbles: true }))
  }
  const outside = (): HTMLButtonElement => {
    const button = document.createElement('button')
    document.body.appendChild(button)
    return button
  }

  beforeAll(() => {
    // jsdom has no layout: scrolling the active entry into view is a no-op there.
    Element.prototype.scrollIntoView = jest.fn()
  })

  afterEach(() => {
    TestBed.resetTestingModule()
    document.body.innerHTML = ''
    localStorage.clear()
  })

  beforeEach(() => localStorage.clear())

  describe('the chip', () => {
    it('is the only chip, and names the agent defaults when nothing is chosen', () => {
      const { host } = render()

      expect(host.querySelectorAll('.case-settings__chip')).toHaveLength(1)
      expect(chipText(host)).toBe('default · agent default')
    })

    it('names the effort and the model in use', () => {
      const { host } = render({ model: 'BIG', effort: ReasoningEffort.XHIGH })

      expect(chipText(host)).toBe('xhigh · BIG')
    })

    it('has an accessible name that contains the text it shows, and announces a dialog', () => {
      const { host } = render({ model: 'BIG', effort: ReasoningEffort.HIGH })

      expect(chip(host).getAttribute('aria-label')).toBe('Model and reasoning effort: high · BIG')
      // WCAG 2.5.3: the value shown is part of the name.
      expect(chip(host).getAttribute('aria-label')).toContain(chipText(host))
      expect(chip(host).getAttribute('aria-haspopup')).toBe('dialog')
      expect(chip(host).hasAttribute('role')).toBe(false)
    })

    it('has an icon, a lightbulb, that assistive technologies do not read, and a name that is still the text', () => {
      const { host } = render({ model: 'BIG', effort: ReasoningEffort.HIGH })

      const icon = chip(host).querySelector('.case-settings__chip-icon')!
      expect(icon.textContent?.trim()).toBe('lightbulb')
      expect(icon.getAttribute('aria-hidden')).toBe('true')
      expect(chip(host).getAttribute('aria-label')).toBe('Model and reasoning effort: high · BIG')
    })

    it('is inert when disabled', () => {
      const rendered = render({ disabled: true })

      expect(chip(rendered.host).disabled).toBe(true)
      chip(rendered.host).click()
      rendered.settle()

      expect(popover(rendered.host)).toBeNull()
    })

    describe('tooltip', () => {
      const hint = 'Address an agent with @ to change its model or effort'

      it('says why the chip is inert when the host gives a reason', () => {
        expect(chip(render({ disabled: true, disabledHint: hint }).host).title).toBe(hint)
      })

      it('keeps the usual tooltip when it is disabled without a reason', () => {
        const { host } = render({ disabled: true })

        expect(chip(host).title).toContain('Reasoning effort and AI model of this case')
      })

      it('keeps the usual tooltip while it is enabled, whatever the reason given', () => {
        const { host } = render({ disabled: false, disabledHint: hint })

        expect(chip(host).title).toContain('Reasoning effort and AI model of this case')
        expect(chip(host).title).not.toBe(hint)
      })
    })
  })

  describe('the effective settings', () => {
    const EFFECTIVE = {
      agentName: 'Archay',
      modelAlias: 'BIG',
      apiModelName: 'claude-opus-4-5',
      reasoningEffort: undefined,
      requestedReasoningEffort: undefined,
      effortApplies: true,
    }
    const parts = (host: HTMLElement): HTMLElement[] =>
      Array.from(host.querySelectorAll<HTMLElement>('.case-settings__chip-part'))
    const inheritedFlags = (host: HTMLElement): boolean[] =>
      parts(host).map((part) => part.classList.contains('case-settings__chip-part--inherited'))

    function renderEffective(
      inputs: Parameters<typeof render>[0] = {},
      effective: EffectiveSettings | null = EFFECTIVE
    ): Rendered {
      const rendered = render(inputs)
      rendered.ref.setInput('effective', effective)
      rendered.settle()
      return rendered
    }

    it('shows the real model and `auto` instead of the agent default, both marked inherited', () => {
      const { host } = renderEffective()

      expect(chipText(host)).toBe('auto · claude-opus-4-5')
      expect(inheritedFlags(host)).toEqual([true, true])
      expect(chip(host).getAttribute('aria-label')).toContain(chipText(host))
      expect(chip(host).title).toContain('Archay')
      expect(chip(host).title).toContain('BIG')
    })

    it('shows a chosen effort and a chosen model as chosen', () => {
      const { host } = renderEffective({ model: 'BIG', effort: ReasoningEffort.HIGH })

      expect(chipText(host)).toBe('high · claude-opus-4-5')
      expect(inheritedFlags(host)).toEqual([false, false])
    })

    it('leaves the effort and its separator out when the model takes none, and greys out the slider for Default', () => {
      const { host, settle } = renderEffective({}, { ...EFFECTIVE, effortApplies: false })

      expect(chipText(host)).toBe('claude-opus-4-5')
      expect(parts(host)).toHaveLength(1)

      chip(host).click()
      settle()

      expect(slider(host).getAttribute('aria-disabled')).toBe('true')
    })

    it('keeps the hint of a disabled chip as its tooltip', () => {
      const { host } = renderEffective({ disabled: true, disabledHint: 'Address an agent with @' })

      expect(chip(host).title).toBe('Address an agent with @')
    })

    it('keeps the display of the case while nothing is resolved', () => {
      const { host } = renderEffective({}, null)

      expect(chipText(host)).toBe('default · agent default')
      expect(chip(host).title).toContain('Reasoning effort and AI model of this case')
    })

    describe('the inherited effort in the popover', () => {
      const MEDIUM: EffectiveSettings = { ...EFFECTIVE, reasoningEffort: ReasoningEffort.MEDIUM }
      const level = (host: HTMLElement): string | undefined =>
        host.querySelector('.model-effort__level')?.textContent?.trim()
      const reset = (host: HTMLElement): HTMLButtonElement =>
        host.querySelector<HTMLButtonElement>('agentos-model-effort-popover ds-icon-button button')!

      it('shows the effective level on the header and the slider while the case has none', () => {
        const rendered = renderEffective({}, MEDIUM)

        openByClick(rendered)

        expect(level(rendered.host)).toBe('medium')
        expect(slider(rendered.host).getAttribute('aria-valuenow')).toBe('2')
        expect(reset(rendered.host).disabled).toBe(true)
      })

      it('saves nothing when the popover opens, closes or is destroyed', () => {
        const rendered = renderEffective({}, MEDIUM)

        openByClick(rendered)
        chip(rendered.host).click()
        rendered.settle()
        expect(popover(rendered.host)).toBeNull()
        openByClick(rendered)
        TestBed.resetTestingModule()

        expect(rendered.efforts).toEqual([])
      })

      it('shows the level of the case, never the inherited one, when the case chose one', () => {
        const rendered = renderEffective({ effort: ReasoningEffort.HIGH }, MEDIUM)

        openByClick(rendered)

        expect(level(rendered.host)).toBe('high')
        expect(slider(rendered.host).getAttribute('aria-valuenow')).toBe('3')
      })

      it('shows no inherited level when the effort does not apply to the model', () => {
        const rendered = renderEffective({}, { ...MEDIUM, effortApplies: false })

        openByClick(rendered)

        expect(slider(rendered.host).getAttribute('aria-disabled')).toBe('true')
        expect(slider(rendered.host).hasAttribute('aria-valuenow')).toBe(false)
        expect(level(rendered.host)).toBe('default')
      })

      it('shows no inherited level when the chosen model takes no effort, whatever the effective says', () => {
        const rendered = renderEffective({ model: 'BIG', choices: CHOICES_WITH_PROVIDERS }, MEDIUM)

        openByClick(rendered)

        expect(slider(rendered.host).getAttribute('aria-disabled')).toBe('true')
        expect(slider(rendered.host).hasAttribute('aria-valuenow')).toBe(false)
      })

      it('keeps the default display when the effective level is unknown (auto)', () => {
        const rendered = renderEffective({}, EFFECTIVE)

        openByClick(rendered)

        expect(level(rendered.host)).toBe('default')
        expect(slider(rendered.host).hasAttribute('aria-valuenow')).toBe(false)
      })

      it('keeps the default display while nothing is resolved', () => {
        const rendered = renderEffective({}, null)

        openByClick(rendered)

        expect(level(rendered.host)).toBe('default')
        expect(slider(rendered.host).hasAttribute('aria-valuenow')).toBe(false)
      })

      it('moves from the inherited level with the keyboard, and saves the result once it rests', fakeAsync(() => {
        const rendered = renderEffective({}, MEDIUM)
        openByClick(rendered)

        keydown(slider(rendered.host), 'ArrowRight')
        rendered.settle()
        expect(rendered.efforts).toEqual([])
        tick(EFFORT_COMMIT_DELAY_MS)

        expect(rendered.efforts.map((o) => o.effort)).toEqual([ReasoningEffort.HIGH])
      }))

      it('shows the inherited level again once an explicit level is reset', () => {
        const rendered = renderEffective({ effort: ReasoningEffort.LOW }, MEDIUM)
        openByClick(rendered)
        expect(level(rendered.host)).toBe('low')

        reset(rendered.host).click()
        rendered.settle()
        expect(rendered.efforts.map((o) => o.effort)).toEqual([null])

        rendered.ref.setInput('effort', null)
        rendered.settle()

        expect(level(rendered.host)).toBe('medium')
        expect(slider(rendered.host).getAttribute('aria-valuenow')).toBe('2')
        expect(reset(rendered.host).disabled).toBe(true)
      })
    })
  })

  describe('the popover', () => {
    it('opens on a click, with aria-expanded and aria-controls pointing at the dialog while open only', () => {
      const rendered = render()
      expect(chip(rendered.host).getAttribute('aria-expanded')).toBe('false')
      expect(chip(rendered.host).hasAttribute('aria-controls')).toBe(false)

      openByClick(rendered)

      expect(popover(rendered.host)).not.toBeNull()
      expect(chip(rendered.host).getAttribute('aria-expanded')).toBe('true')
      const dialog = document.getElementById(chip(rendered.host).getAttribute('aria-controls')!)
      expect(dialog?.getAttribute('role')).toBe('dialog')

      chip(rendered.host).click()
      rendered.settle()
      expect(popover(rendered.host)).toBeNull()
      expect(chip(rendered.host).getAttribute('aria-expanded')).toBe('false')
      expect(chip(rendered.host).hasAttribute('aria-controls')).toBe(false)
    })

    it.each(['ArrowDown', 'Enter', ' '])(
      'opens on %j without a click, and moves the focus to the search field',
      (name) => {
        const rendered = render()
        chip(rendered.host).focus()

        const event = keydown(chip(rendered.host), name)
        rendered.settle()

        expect(event.defaultPrevented).toBe(true)
        expect(popover(rendered.host)).not.toBeNull()
        expect(document.activeElement).toBe(search(rendered.host))
      }
    )

    it('moves the focus to the search field when opened by a click', () => {
      const rendered = render()

      openByClick(rendered)

      expect(document.activeElement).toBe(search(rendered.host))
    })

    it('opens just above the chip: the popover and the chip share the same anchor', () => {
      const rendered = render()
      openByClick(rendered)

      const anchor = rendered.host.querySelector('.case-settings__anchor')!
      expect(anchor.contains(chip(rendered.host))).toBe(true)
      expect(anchor.querySelector('agentos-model-effort-popover')).not.toBeNull()
    })

    it('keeps the inline pickers of the typed commands out of the anchor of the chip', () => {
      const rendered = render()

      rendered.autocomplete.showEffortLevels()
      rendered.settle()

      const anchor = rendered.host.querySelector('.case-settings__anchor')!
      expect(rendered.host.querySelector('agentos-effort-autocomplete')).not.toBeNull()
      expect(anchor.querySelector('agentos-effort-autocomplete')).toBeNull()
    })

    it('does not open the keys it does not handle, nor on Ctrl', () => {
      const rendered = render()

      for (const name of ['Tab', 'a', 'Escape', 'ArrowUp']) {
        expect(keydown(chip(rendered.host), name).defaultPrevented).toBe(false)
      }
      expect(keydown(chip(rendered.host), 'Enter', { ctrlKey: true }).defaultPrevented).toBe(false)
      rendered.settle()

      expect(popover(rendered.host)).toBeNull()
    })

    it('does not take the click that Space fires on release', () => {
      const rendered = render()
      const keyup = new KeyboardEvent('keyup', { key: ' ', bubbles: true, cancelable: true })

      chip(rendered.host).dispatchEvent(keyup)

      expect(keyup.defaultPrevented).toBe(true)
    })

    it('stays closed while the host says neither the effort nor the model can be changed', () => {
      const rendered = render({}, { effort: () => false, model: () => false })

      openByClick(rendered)

      expect(popover(rendered.host)).toBeNull()
    })

    it('opens when only one of the two can be changed', () => {
      const rendered = render({}, { effort: () => false, model: () => true })

      openByClick(rendered)

      expect(popover(rendered.host)).not.toBeNull()
    })

    it('shows the effort and the model in use, and the models of the host', () => {
      const rendered = render({ model: 'SMALL', effort: ReasoningEffort.LOW })

      openByClick(rendered)

      expect(rendered.host.querySelector('.model-effort__level')?.textContent?.trim()).toBe('low')
      expect(search(rendered.host).placeholder).toBe('SMALL')
      expect(slider(rendered.host).getAttribute('aria-valuenow')).toBe('1')
    })

    it('lists Default first, then the models, with the checkmark on the one in use, without a second click', () => {
      const rendered = render({ model: 'BIG' })

      openByClick(rendered)

      expect(options(rendered.host).map((o) => o.querySelector('.ds-option-list__label')?.textContent?.trim())).toEqual(
        ['Default', 'BIG', 'SMALL']
      )
      expect(options(rendered.host)[0]!.textContent).toContain('Recommended set of models')
      expect(options(rendered.host).map((o) => o.querySelector('.ds-option-list__check') !== null)).toEqual([
        false,
        true,
        false,
      ])
    })

    describe('picking a model', () => {
      it('emits it, Default included, remembers it, closes the popover and focuses the chip', () => {
        const rendered = render({ model: 'BIG' })
        openByClick(rendered)

        options(rendered.host)[2]!.click()
        rendered.settle()

        expect(rendered.models.map((choice) => choice.model)).toEqual(['SMALL'])
        expect(popover(rendered.host)).toBeNull()
        expect(document.activeElement).toBe(chip(rendered.host))
        expect(JSON.parse(localStorage.getItem(RECENT_MODELS_KEY)!)).toEqual(['SMALL'])

        openByClick(rendered)
        // SMALL is now a recent model, so it comes first: Default is the second option.
        options(rendered.host)[1]!.click()
        rendered.settle()

        expect(rendered.models.map((choice) => choice.model)).toEqual(['SMALL', null])
        // Default is not a recent model.
        expect(JSON.parse(localStorage.getItem(RECENT_MODELS_KEY)!)).toEqual(['SMALL'])
      })

      it('is done with Enter after typing in the field', () => {
        const rendered = render({ model: 'BIG' })
        openByClick(rendered)
        search(rendered.host).value = 'sma'
        search(rendered.host).dispatchEvent(new Event('input', { bubbles: true }))
        rendered.settle()

        const enter = keydown(search(rendered.host), 'Enter')
        rendered.settle()

        expect(enter.defaultPrevented).toBe(true)
        expect(rendered.models.map((choice) => choice.model)).toEqual(['SMALL'])
        expect(popover(rendered.host)).toBeNull()
        expect(document.activeElement).toBe(chip(rendered.host))
      })

      it('shows the models picked before in a Recent group, the model in use left out', () => {
        localStorage.setItem(RECENT_MODELS_KEY, JSON.stringify(['SMALL', 'BIG']))
        const rendered = render({ model: 'SMALL' })

        openByClick(rendered)

        expect(rendered.host.querySelector('.ds-option-list__group')?.textContent?.trim()).toBe('Recent')
        expect(options(rendered.host)[0]!.querySelector('.ds-option-list__label')?.textContent?.trim()).toBe('BIG')
        expect(options(rendered.host)).toHaveLength(3)
      })
    })

    describe('the effort that does not apply', () => {
      it('greys out the slider, skips it for Tab, when the model in use is known to take no effort', () => {
        const rendered = render({ model: 'big', choices: CHOICES_WITH_PROVIDERS })

        openByClick(rendered)

        expect(slider(rendered.host).getAttribute('aria-disabled')).toBe('true')
        expect(slider(rendered.host).getAttribute('tabindex')).toBe('-1')
      })

      it('keeps the slider usable for a model that takes effort, an unknown one and Default', () => {
        for (const model of ['SMALL', 'unknown', null]) {
          const rendered = render({ model, choices: CHOICES_WITH_PROVIDERS })

          openByClick(rendered)

          expect(slider(rendered.host).hasAttribute('aria-disabled')).toBe(false)
          expect(slider(rendered.host).getAttribute('tabindex')).toBe('0')
          TestBed.resetTestingModule()
        }
      })

      it('keeps the slider usable when the host knows nothing about the providers', () => {
        const rendered = render({ model: 'BIG' })

        openByClick(rendered)

        expect(slider(rendered.host).hasAttribute('aria-disabled')).toBe(false)
      })
    })

    it('closes the popover when a typed command opens its inline picker', () => {
      const rendered = render()
      openByClick(rendered)

      rendered.autocomplete.onInput('/model b', { set: jest.fn() })
      rendered.settle()

      expect(popover(rendered.host)).toBeNull()
      expect(rendered.host.querySelector('agentos-model-autocomplete')).not.toBeNull()
    })

    it('closes an inline picker when it opens', () => {
      const rendered = render()
      rendered.autocomplete.showEffortLevels()
      rendered.settle()
      expect(rendered.host.querySelector('agentos-effort-autocomplete')).not.toBeNull()

      openByClick(rendered)

      expect(rendered.autocomplete.effortSuggestions()).toEqual([])
      expect(popover(rendered.host)).not.toBeNull()
    })
  })

  describe('the effort of the slider', () => {
    const move = (host: HTMLElement, name: string): void => {
      keydown(slider(host), name)
    }

    it('is saved once the slider has rested, one change for a run of presses', fakeAsync(() => {
      const rendered = render()
      openByClick(rendered)

      move(rendered.host, 'ArrowRight')
      rendered.settle()
      expect(rendered.efforts).toEqual([])
      tick(EFFORT_COMMIT_DELAY_MS)

      expect(rendered.efforts.map((o) => o.effort)).toEqual([ReasoningEffort.NONE])
    }))

    it('is one save for three quick presses: the last level', fakeAsync(() => {
      const rendered = render()
      openByClick(rendered)

      for (let i = 0; i < 3; i++) {
        move(rendered.host, 'ArrowRight')
        rendered.settle()
        tick(EFFORT_COMMIT_DELAY_MS / 3)
      }
      tick(EFFORT_COMMIT_DELAY_MS)

      expect(rendered.efforts.map((o) => o.effort)).toEqual([ReasoningEffort.MEDIUM])
    }))

    it('shows the pending level at once, in the popover and on the chip', fakeAsync(() => {
      const rendered = render({ effort: ReasoningEffort.LOW })
      openByClick(rendered)

      move(rendered.host, 'End')
      rendered.settle()

      expect(rendered.host.querySelector('.model-effort__level')?.textContent?.trim()).toBe('max')
      expect(chipText(rendered.host)).toBe('max · agent default')
      flush()
    }))

    it('is saved at once when the popover closes before the delay', fakeAsync(() => {
      const rendered = render()
      openByClick(rendered)
      move(rendered.host, 'End')
      rendered.settle()

      chip(rendered.host).click()
      rendered.settle()

      expect(rendered.efforts.map((o) => o.effort)).toEqual([ReasoningEffort.MAX])
      tick(EFFORT_COMMIT_DELAY_MS)
      expect(rendered.efforts).toHaveLength(1)
    }))

    it('is saved at once when the component is destroyed before the delay', fakeAsync(() => {
      const rendered = render()
      openByClick(rendered)
      move(rendered.host, 'Home')
      rendered.settle()

      TestBed.resetTestingModule()

      expect(rendered.efforts.map((o) => o.effort)).toEqual([ReasoningEffort.NONE])
      tick(EFFORT_COMMIT_DELAY_MS)
      expect(rendered.efforts).toHaveLength(1)
    }))

    it('saves nothing when the level is the one already in use', fakeAsync(() => {
      const rendered = render({ effort: ReasoningEffort.HIGH })
      openByClick(rendered)

      move(rendered.host, 'ArrowRight')
      rendered.settle()
      move(rendered.host, 'ArrowLeft')
      rendered.settle()
      tick(EFFORT_COMMIT_DELAY_MS)

      expect(rendered.efforts).toEqual([])
    }))

    it('is reset at once, with a null effort', fakeAsync(() => {
      const rendered = render({ effort: ReasoningEffort.HIGH })
      openByClick(rendered)

      rendered.host.querySelector<HTMLButtonElement>('agentos-model-effort-popover ds-icon-button button')!.click()
      rendered.settle()

      expect(rendered.efforts.map((o) => o.effort)).toEqual([null])
      tick(EFFORT_COMMIT_DELAY_MS)
      expect(rendered.efforts).toHaveLength(1)
    }))

    it('drops the level waiting when the reset follows it', fakeAsync(() => {
      const rendered = render({ effort: ReasoningEffort.HIGH })
      openByClick(rendered)
      move(rendered.host, 'End')
      rendered.settle()

      rendered.host.querySelector<HTMLButtonElement>('agentos-model-effort-popover ds-icon-button button')!.click()
      rendered.settle()
      tick(EFFORT_COMMIT_DELAY_MS)

      expect(rendered.efforts.map((o) => o.effort)).toEqual([null])
    }))
  })

  describe('dismissal', () => {
    it('closes the popover on a pointerdown outside, and keeps it on one inside', () => {
      const rendered = render()
      openByClick(rendered)

      pointerDown(slider(rendered.host))
      pointerDown(chip(rendered.host))
      expect(popover(rendered.host)).not.toBeNull()

      pointerDown(document.body)
      rendered.settle()

      expect(popover(rendered.host)).toBeNull()
    })

    it('closes the popover when the backdrop is tapped', () => {
      const rendered = render()
      openByClick(rendered)

      rendered.host.querySelector<HTMLElement>('.case-settings__backdrop')!.click()
      rendered.settle()

      expect(popover(rendered.host)).toBeNull()
    })

    it('closes the popover on Escape, changes no model, and gives the focus back to the chip', () => {
      const rendered = render({ model: 'BIG' })
      openByClick(rendered)
      expect(document.activeElement).toBe(search(rendered.host))

      const event = keydown(search(rendered.host), 'Escape')
      rendered.settle()

      expect(event.defaultPrevented).toBe(true)
      expect(popover(rendered.host)).toBeNull()
      expect(document.activeElement).toBe(chip(rendered.host))
      expect(rendered.models).toEqual([])
    })

    it('closes the popover on Escape from the list too, with a model moved to and typed text', () => {
      const rendered = render({ model: 'BIG' })
      openByClick(rendered)
      search(rendered.host).value = 'sma'
      search(rendered.host).dispatchEvent(new Event('input', { bubbles: true }))
      rendered.settle()
      rendered.host.querySelector<HTMLElement>('agentos-model-effort-popover [role="listbox"]')!.focus()

      keydown(document.activeElement!, 'Escape')
      rendered.settle()

      expect(popover(rendered.host)).toBeNull()
      expect(rendered.models).toEqual([])
      expect(document.activeElement).toBe(chip(rendered.host))
    })

    it('leaves Escape alone while nothing is open, so that a surrounding drawer gets it', () => {
      const rendered = render()
      openByClick(rendered)
      pointerDown(document.body)
      rendered.settle()

      const event = keydown(document.body, 'Escape')

      expect(event.defaultPrevented).toBe(false)
    })

    it('closes the popover when the focus leaves for something outside, and keeps it for something inside', () => {
      const rendered = render()
      openByClick(rendered)

      slider(rendered.host).dispatchEvent(
        new FocusEvent('focusout', { bubbles: true, relatedTarget: search(rendered.host) })
      )
      expect(popover(rendered.host)).not.toBeNull()

      slider(rendered.host).dispatchEvent(new FocusEvent('focusout', { bubbles: true, relatedTarget: outside() }))
      rendered.settle()

      expect(popover(rendered.host)).toBeNull()
    })

    it('cancels the mousedown on the sheet, but not on its controls', () => {
      const rendered = render()
      openByClick(rendered)
      const mousedown = (target: Element): MouseEvent => {
        const event = new MouseEvent('mousedown', { bubbles: true, cancelable: true })
        target.dispatchEvent(event)
        return event
      }

      expect(mousedown(rendered.host.querySelector('.case-settings__picker--popover')!).defaultPrevented).toBe(true)
      expect(mousedown(slider(rendered.host)).defaultPrevented).toBe(false)
      expect(mousedown(search(rendered.host)).defaultPrevented).toBe(false)
    })

    it('keeps the backdrop out of the accessibility tree and of the tab order', () => {
      const rendered = render()
      openByClick(rendered)

      const backdrop = rendered.host.querySelector('.case-settings__backdrop')!
      expect(backdrop.getAttribute('aria-hidden')).toBe('true')
      expect(backdrop.hasAttribute('tabindex')).toBe(false)
    })
  })

  // The typed commands keep their inline pickers, which the host drives from the textarea.
  describe('the pickers of the typed commands', () => {
    const settleRef = (rendered: Rendered): void => rendered.settle()

    it('shows the model picker for /model, the way back first, with the models of the host', () => {
      const rendered = render()

      rendered.autocomplete.onInput('/model', { set: jest.fn() })
      settleRef(rendered)

      expect(rendered.autocomplete.modelSuggestions().map((c) => c.model)).toEqual([null, 'BIG', 'SMALL'])
      expect(rendered.host.querySelector('agentos-model-autocomplete')).not.toBeNull()
      expect(rendered.host.querySelector('agentos-effort-autocomplete')).toBeNull()
    })

    it('filters the model picker by the name typed', () => {
      const rendered = render()

      rendered.autocomplete.onInput('/model b', { set: jest.fn() })
      settleRef(rendered)

      expect(rendered.host.querySelectorAll('agentos-model-autocomplete li')).toHaveLength(1)
    })

    it('shows the effort picker, default entry first, and closes the model one', () => {
      const rendered = render()
      rendered.autocomplete.showModelChoices()

      rendered.autocomplete.showEffortLevels()
      settleRef(rendered)

      expect(rendered.autocomplete.effortSuggestions()[0]?.effort).toBeNull()
      expect(rendered.autocomplete.modelSuggestions()).toEqual([])
      expect(rendered.host.querySelector('agentos-effort-autocomplete')).not.toBeNull()
      expect(rendered.host.querySelector('agentos-model-autocomplete')).toBeNull()
    })

    it('emits the model picked, the way back to each agent included, and remembers it', () => {
      const rendered = render({ model: 'BIG' })
      rendered.autocomplete.showModelChoices()
      settleRef(rendered)

      const items = rendered.host.querySelectorAll<HTMLLIElement>('agentos-model-autocomplete li')
      items[2]!.click()
      items[0]!.click()

      expect(rendered.models.map((choice) => choice.model)).toEqual(['SMALL', null])
      expect(JSON.parse(localStorage.getItem(RECENT_MODELS_KEY)!)).toEqual(['SMALL'])
    })

    it('emits the effort picked, the way back to the default included', () => {
      const rendered = render({ effort: ReasoningEffort.LOW })
      rendered.autocomplete.showEffortLevels()
      settleRef(rendered)

      const items = rendered.host.querySelectorAll<HTMLLIElement>('agentos-effort-autocomplete li')
      items[0]!.click()
      items[4]!.click()

      expect(rendered.efforts.map((option) => option.effort)).toEqual([null, ReasoningEffort.HIGH])
    })

    it('marks the choice in use as current in the picker', () => {
      const rendered = render({ model: 'SMALL' })
      rendered.autocomplete.showModelChoices()
      settleRef(rendered)

      const current = Array.from(rendered.host.querySelectorAll('agentos-model-autocomplete li')).filter((li) =>
        li.textContent?.includes('current')
      )
      expect(current).toHaveLength(1)
      expect(current[0]!.textContent).toContain('/model SMALL')
    })

    it('closes a picker when it asks to be dismissed', () => {
      const rendered = render()
      rendered.autocomplete.showModelChoices()
      settleRef(rendered)

      rendered.ref.instance.modelPicker()!.navigate('Escape')
      settleRef(rendered)

      expect(rendered.autocomplete.modelSuggestions()).toEqual([])
      expect(rendered.host.querySelector('agentos-model-autocomplete')).toBeNull()
    })

    it('exposes the pickers so that the host can drive them from the keyboard', () => {
      const rendered = render()
      expect(rendered.ref.instance.modelPicker()).toBeUndefined()
      expect(rendered.ref.instance.effortPicker()).toBeUndefined()

      rendered.autocomplete.showModelChoices()
      settleRef(rendered)

      expect(rendered.ref.instance.modelPicker()).toBeDefined()
    })

    it('gives the model and the effort pickers ids that never collide, nor with the popover', () => {
      const rendered = render()
      rendered.autocomplete.showModelChoices()
      settleRef(rendered)
      const ids = (kind: string): string[] =>
        Array.from(rendered.host.querySelectorAll(`agentos-${kind}-autocomplete [role="option"]`)).map((li) => li.id)
      const modelIds = ids('model')
      rendered.autocomplete.showEffortLevels()
      settleRef(rendered)
      const effortIds = ids('effort')

      expect(new Set([...modelIds, ...effortIds]).size).toBe(modelIds.length + effortIds.length)
      expect(modelIds[0]).toMatch(/^case-settings-\d+-model-option-0$/)
      expect(effortIds[0]).toMatch(/^case-settings-\d+-effort-option-0$/)
    })

    it('keeps the focus on the chip after a pick made with the mouse, and gives it back when it was lost', () => {
      const rendered = render()
      rendered.autocomplete.showModelChoices()
      settleRef(rendered)
      chip(rendered.host).focus()
      rendered.host.querySelectorAll<HTMLElement>('agentos-model-autocomplete li')[1]!.click()
      expect(document.activeElement).toBe(chip(rendered.host))

      rendered.autocomplete.showEffortLevels()
      settleRef(rendered)
      ;(document.activeElement as HTMLElement | null)?.blur()
      rendered.host.querySelectorAll<HTMLElement>('agentos-effort-autocomplete li')[2]!.click()

      expect(document.activeElement).toBe(chip(rendered.host))
    })

    it('cancels the mousedown on an option so that the focus stays where it is', () => {
      const rendered = render()
      rendered.autocomplete.showModelChoices()
      settleRef(rendered)

      const option = rendered.host.querySelector('agentos-model-autocomplete [role="option"]')!
      const event = new MouseEvent('mousedown', { bubbles: true, cancelable: true })
      option.dispatchEvent(event)

      expect(event.defaultPrevented).toBe(true)
    })

    it('leaves the focus in the textarea when the picker was opened by the command', () => {
      const rendered = render()
      const textarea = document.createElement('textarea')
      document.body.appendChild(textarea)
      textarea.focus()

      rendered.autocomplete.onInput('/model b', { set: jest.fn() })
      settleRef(rendered)
      rendered.host.querySelector<HTMLElement>('agentos-model-autocomplete li')!.click()

      expect(rendered.models.map((choice) => choice.model)).toEqual(['BIG'])
      expect(document.activeElement).toBe(textarea)
    })

    it('keeps a picker opened by the command open while the focus is in the textarea outside', () => {
      const rendered = render()
      const textarea = document.createElement('textarea')
      document.body.appendChild(textarea)
      textarea.focus()
      rendered.autocomplete.onInput('/model', { set: jest.fn() })
      settleRef(rendered)

      textarea.dispatchEvent(new FocusEvent('focusout', { bubbles: true, relatedTarget: outside() }))

      expect(rendered.autocomplete.modelSuggestions().length).toBeGreaterThan(0)
    })

    it('closes a picker on a pointerdown outside, keeps it on one inside', () => {
      const rendered = render()
      rendered.autocomplete.showEffortLevels()
      settleRef(rendered)

      pointerDown(rendered.host.querySelector('agentos-effort-autocomplete li')!)
      pointerDown(chip(rendered.host))
      expect(rendered.autocomplete.effortSuggestions().length).toBeGreaterThan(0)

      pointerDown(document.body)

      expect(rendered.autocomplete.effortSuggestions()).toEqual([])
    })

    it('dismisses without any change detection in between: the listeners do not wait for an effect', () => {
      const rendered = render()
      // Opened straight through the shared service, nothing rendered or detected since.
      rendered.autocomplete.showModelChoices()

      pointerDown(document.body)

      expect(rendered.autocomplete.modelSuggestions()).toEqual([])

      rendered.autocomplete.showEffortLevels()
      const event = keydown(document.body, 'Escape')

      expect(event.defaultPrevented).toBe(true)
      expect(rendered.autocomplete.effortSuggestions()).toEqual([])
    })

    it('closes the picker when the backdrop is tapped', () => {
      const rendered = render()
      rendered.autocomplete.showModelChoices()
      settleRef(rendered)

      rendered.host.querySelector<HTMLElement>('.case-settings__backdrop')!.click()

      expect(rendered.autocomplete.modelSuggestions()).toEqual([])
    })

    it('closes the picker on Escape anywhere, and gives the focus back to the chip', () => {
      const rendered = render()
      rendered.autocomplete.showEffortLevels()
      settleRef(rendered)
      chip(rendered.host).focus()

      const event = keydown(document.body, 'Escape')
      settleRef(rendered)

      expect(event.defaultPrevented).toBe(true)
      expect(rendered.autocomplete.effortSuggestions()).toEqual([])
      expect(document.activeElement).toBe(chip(rendered.host))
    })
  })
})
