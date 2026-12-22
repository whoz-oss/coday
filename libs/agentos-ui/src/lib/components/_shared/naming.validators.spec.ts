import { FormControl } from '@angular/forms'
import { agentNameValidator, isScreamingCaseName, screamingCaseNameValidator } from './naming.validators'

describe('naming validators', () => {
  describe('agentNameValidator', () => {
    it.each(['My_Agent-01', 'my-agent', 'GITHUB', 'a'])('accepts %s', (name) => {
      expect(agentNameValidator()(new FormControl(name))).toBeNull()
    })

    it.each(['my agent', 'agent!', 'agént', 'agent.x', 'agent/x'])('refuses %s', (name) => {
      expect(agentNameValidator()(new FormControl(name))).toEqual({ agentName: true })
    })

    it.each(['all', 'All', 'ALL', ' all '])('refuses the reserved name %s with its own error', (name) => {
      expect(agentNameValidator()(new FormControl(name))).toEqual({ agentNameReserved: true })
    })

    it('accepts names that only look like the reserved one', () => {
      for (const name of ['allies', 'all-hands', 'al']) {
        expect(agentNameValidator()(new FormControl(name))).toBeNull()
      }
    })

    it('accepts an unchanged legacy name all, and refuses another spelling of it', () => {
      const validator = agentNameValidator(() => 'all')
      expect(validator(new FormControl('all'))).toBeNull()
      expect(validator(new FormControl('ALL'))).toEqual({ agentNameReserved: true })
    })
  })

  describe('isScreamingCaseName', () => {
    it.each(['GITHUB', 'ATLASSIAN_JIRA', 'GPT5', 'A_1'])('accepts %s', (name) => {
      expect(isScreamingCaseName(name)).toBe(true)
    })

    it.each(['github', 'Atlassian Jira', 'OPENAI-BIG', '_JIRA', 'JIRA_', 'JIRA__X', 'JIRA X'])('refuses %s', (name) => {
      expect(isScreamingCaseName(name)).toBe(false)
    })
  })

  describe.each([
    ['agentNameValidator', agentNameValidator, 'agentName', 'My_Agent-01', 'my agent'],
    ['screamingCaseNameValidator', screamingCaseNameValidator, 'screamingCaseName', 'MY_NAME', 'my name'],
  ])('%s', (_label, factory, errorKey, valid, invalid) => {
    it('returns null for a valid value, with surrounding spaces trimmed', () => {
      expect(factory()(new FormControl(valid))).toBeNull()
      expect(factory()(new FormControl(` ${valid} `))).toBeNull()
    })

    it('reports its error key for an invalid value', () => {
      expect(factory()(new FormControl(invalid))).toEqual({ [errorKey]: true })
    })

    it('lets empty and whitespace-only values pass, required reports them', () => {
      expect(factory()(new FormControl(''))).toBeNull()
      expect(factory()(new FormControl('   '))).toBeNull()
      expect(factory()(new FormControl(null))).toBeNull()
    })

    it('accepts the grandfathered value even when invalid, and nothing else', () => {
      const validator = factory(() => invalid)
      expect(validator(new FormControl(invalid))).toBeNull()
      expect(validator(new FormControl(`${invalid}2`))).toEqual({ [errorKey]: true })
    })

    it('reads the grandfathered value lazily', () => {
      let grandfathered: string | null = null
      const validator = factory(() => grandfathered)
      const control = new FormControl(invalid)
      expect(validator(control)).toEqual({ [errorKey]: true })
      grandfathered = invalid
      expect(validator(control)).toBeNull()
    })
  })
})
