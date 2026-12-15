import { EffectiveSettings, ReasoningEffort } from '@whoz-oss/agentos-api-client'
import { chipText, chipView } from './effective-settings-label'

const EFFECTIVE: EffectiveSettings = {
  agentName: 'Archay',
  modelAlias: 'BIG',
  apiModelName: 'claude-opus-4-5',
  reasoningEffort: undefined,
  requestedReasoningEffort: undefined,
  effortApplies: true,
}

describe('chipView', () => {
  describe('without effective settings', () => {
    it('keeps the display of the case: the agent default for what is not chosen', () => {
      const view = chipView(null, null, null)

      expect(view.effort).toEqual({ text: 'default', inherited: true })
      expect(view.model).toEqual({ text: 'agent default', inherited: true })
      expect(view.title).toBeNull()
      expect(chipText(view)).toBe('default · agent default')
    })

    it('shows what is chosen as chosen', () => {
      const view = chipView('BIG', ReasoningEffort.XHIGH, null)

      expect(view.effort).toEqual({ text: 'xhigh', inherited: false })
      expect(view.model).toEqual({ text: 'BIG', inherited: false })
      expect(chipText(view)).toBe('xhigh · BIG')
    })

    it('falls back the same way when no model resolved', () => {
      expect(chipView(null, null, { agentName: 'Archay', effortApplies: true }).title).toBeNull()
    })
  })

  describe('with effective settings', () => {
    it('shows the API model name of the agent and `auto` for a null effort, both inherited', () => {
      const view = chipView(null, null, EFFECTIVE)

      expect(view.model).toEqual({ text: 'claude-opus-4-5', inherited: true })
      expect(view.effort).toEqual({ text: 'auto', inherited: true })
      expect(chipText(view)).toBe('auto · claude-opus-4-5')
    })

    it('shows the effort the provider receives when it is inherited', () => {
      const view = chipView(null, null, { ...EFFECTIVE, reasoningEffort: ReasoningEffort.HIGH })

      expect(view.effort).toEqual({ text: 'high', inherited: true })
    })

    it('shows a chosen model as chosen, with the API model name behind it', () => {
      const view = chipView('SMALL', null, { ...EFFECTIVE, modelAlias: 'SMALL', apiModelName: 'claude-haiku' })

      expect(view.model).toEqual({ text: 'claude-haiku', inherited: false })
      expect(view.effort?.inherited).toBe(true)
    })

    it('shows a chosen effort as stored, not as sent', () => {
      const view = chipView(null, ReasoningEffort.MAX, { ...EFFECTIVE, reasoningEffort: ReasoningEffort.HIGH })

      expect(view.effort).toEqual({ text: 'max', inherited: false })
    })

    it('hides the effort when it does not apply to the model', () => {
      const view = chipView(null, ReasoningEffort.HIGH, { ...EFFECTIVE, effortApplies: false })

      expect(view.effort).toBeNull()
      expect(chipText(view)).toBe('claude-opus-4-5')
    })
  })

  describe('the tooltip', () => {
    it('names the agent, the alias and the API model of an inherited model', () => {
      const title = chipView(null, null, EFFECTIVE).title

      expect(title).toContain('Default of agent Archay: BIG → claude-opus-4-5.')
      expect(title).toContain('Effort of the model: auto.')
    })

    it('leaves the alias out when the model has none', () => {
      expect(chipView(null, null, { ...EFFECTIVE, modelAlias: undefined }).title).toContain(
        'Default of agent Archay: claude-opus-4-5.'
      )
    })

    it('says a model was chosen for the case, and which agent uses it', () => {
      const title = chipView('BIG', null, EFFECTIVE).title

      expect(title).toContain('Chosen for this case: BIG → claude-opus-4-5, used by Archay.')
    })

    it('says an effort was chosen for the case', () => {
      expect(chipView(null, ReasoningEffort.LOW, EFFECTIVE).title).toContain('Effort chosen for this case: low.')
    })

    it('says the effort does not apply', () => {
      expect(chipView(null, null, { ...EFFECTIVE, effortApplies: false }).title).toContain(
        'Reasoning effort not applied to this model.'
      )
    })

    it('warns that other agents may run on other models, and how to change them', () => {
      const title = chipView(null, null, EFFECTIVE).title

      expect(title).toContain('with Default, other agents (delegation, @mention) may use other models')
      expect(title).toContain('type /model or /effort')
    })
  })
})
