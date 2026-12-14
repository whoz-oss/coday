import { WorkflowDefinition } from './factory-api.service'
import {
  INTEGER_PATTERN,
  LEGACY_TICKET_INPUT,
  TICKET_PATTERN,
  compareSemver,
  declaredInputs,
  groupLaunchWorkflows,
  provenanceLabel,
} from './launch-definitions'

function definition(
  workflowType: string,
  version: string,
  extra: Partial<WorkflowDefinition> = {}
): WorkflowDefinition {
  return { workflowType, version, definitionHash: 'a'.repeat(64), ...extra }
}

describe('compareSemver', () => {
  it('compares numerically, not as strings', () => {
    expect(compareSemver('1.10.0', '1.9.0')).toBeGreaterThan(0)
    expect(compareSemver('1.9.0', '1.10.0')).toBeLessThan(0)
    expect(compareSemver('2.0.0', '1.99.99')).toBeGreaterThan(0)
    expect(compareSemver('1.2.3', '1.2.3')).toBe(0)
  })

  it('sorts an invalid or missing version last', () => {
    expect(compareSemver('latest', '1.0.0')).toBeLessThan(0)
    expect(compareSemver('1.0.0', undefined)).toBeGreaterThan(0)
    expect(compareSemver('x', 'y')).toBe(0)
  })
})

describe('groupLaunchWorkflows', () => {
  it('groups by workflow name, sorted by name, newest version first', () => {
    const groups = groupLaunchWorkflows([
      definition('ticket-delivery', '1.9.0'),
      definition('accessibility-ticket', '1.1.0'),
      definition('ticket-delivery', '1.10.0'),
      definition('ticket-delivery', '1.2.0'),
    ])
    expect(groups.map((group) => group.workflowType)).toEqual(['accessibility-ticket', 'ticket-delivery'])
    expect(groups[1].versions.map((item) => item.version)).toEqual(['1.10.0', '1.9.0', '1.2.0'])
  })

  it('ignores a definition without a workflow type', () => {
    expect(groupLaunchWorkflows([{ version: '1.0.0' }])).toEqual([])
  })
})

describe('declaredInputs', () => {
  it('falls back to the optional legacy ticket when the definition declares no inputs key', () => {
    expect(declaredInputs(definition('t', '1.0.0'))).toEqual({ inputs: [LEGACY_TICKET_INPUT], legacy: true })
    expect(declaredInputs(definition('t', '1.0.0', { definition: { steps: [] } })).legacy).toBe(true)
    expect(declaredInputs(undefined).legacy).toBe(true)
  })

  it('offers no input for an explicitly empty declaration', () => {
    expect(declaredInputs(definition('t', '1.0.0', { definition: { inputs: [] } }))).toEqual({
      inputs: [],
      legacy: false,
    })
  })

  it('returns the declared inputs', () => {
    const inputs = [{ name: 'ticket', label: 'Issue', type: 'integer' as const, required: true }]
    expect(declaredInputs(definition('t', '1.0.0', { definition: { inputs } }))).toEqual({ inputs, legacy: false })
  })
})

describe('provenanceLabel', () => {
  it('names the registry, the repository or both', () => {
    expect(provenanceLabel(['REGISTRY'])).toBe('Registry')
    expect(provenanceLabel(['REPO'])).toBe('Repo')
    expect(provenanceLabel(['REGISTRY', 'REPO'])).toBe('Registry + Repo')
    expect(provenanceLabel(['REPO', 'REGISTRY'])).toBe('Registry + Repo')
  })

  it('reads an absent or empty provenance as the registry (older backend)', () => {
    expect(provenanceLabel(undefined)).toBe('Registry')
    expect(provenanceLabel(null)).toBe('Registry')
    expect(provenanceLabel([])).toBe('Registry')
  })
})

describe('input patterns', () => {
  it('accepts the supported ticket references only', () => {
    for (const good of ['ABC-123', '#123', '123', 'owner/repo#123']) expect(TICKET_PATTERN.test(good)).toBe(true)
    for (const bad of ['abc-1', 'ABC-0', 'free text', '#0', '']) expect(TICKET_PATTERN.test(bad)).toBe(false)
  })

  it('accepts positive integers of at most 12 digits', () => {
    for (const good of ['1', '1912', '999999999999']) expect(INTEGER_PATTERN.test(good)).toBe(true)
    for (const bad of ['0', '012', '1.5', '-3', '1234567890123', 'x']) expect(INTEGER_PATTERN.test(bad)).toBe(false)
  })
})
