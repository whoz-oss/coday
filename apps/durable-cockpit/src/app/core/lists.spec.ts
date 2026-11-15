import { unlisted, workflowChoices } from './lists'
import { WorkflowTypeOption } from './models'

describe('workflowChoices', () => {
  const option = (workflowType: string, version: string, title?: string): WorkflowTypeOption => ({
    workflowType,
    version,
    title,
  })

  it('offers a type with a single version by its bare type', () => {
    expect(workflowChoices([option('bug-fix', '1.1.0', 'Bug fix')])).toEqual([
      { id: 'bug-fix', label: 'bug-fix (1.1.0) — Bug fix' },
    ])
    expect(workflowChoices([option('bug-fix', '1.1.0')])).toEqual([{ id: 'bug-fix', label: 'bug-fix (1.1.0)' }])
  })

  it('offers a type with several versions once per version, as type@version', () => {
    const choices = workflowChoices([
      option('accessibility-ticket', '1.3.0'),
      option('accessibility-ticket', '1.2.0', 'A11y'),
      option('bug-fix', '1.1.0'),
    ])
    expect(choices).toEqual([
      { id: 'accessibility-ticket@1.3.0', label: 'accessibility-ticket@1.3.0' },
      { id: 'accessibility-ticket@1.2.0', label: 'accessibility-ticket@1.2.0 — A11y' },
      { id: 'bug-fix', label: 'bug-fix (1.1.0)' },
    ])
  })

  it('is empty when Factory lists nothing, and a stored value it does not list stays reachable', () => {
    const choices = workflowChoices([])
    expect(choices).toEqual([])
    expect(unlisted('accessibility-ticket', workflowChoices([option('bug-fix', '1.1.0')]))).toBe('accessibility-ticket')
    expect(unlisted('bug-fix', workflowChoices([option('bug-fix', '1.1.0')]))).toBeNull()
  })
})
