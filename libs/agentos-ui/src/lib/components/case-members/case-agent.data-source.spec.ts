import { AgentConfig } from '@whoz-oss/agentos-api-client'
import { firstValueFrom } from 'rxjs'
import { CaseAgentAutocompleteDataSource, MAX_AGENT_SUGGESTIONS } from './case-agent.data-source'

const agent = (name: string, description?: string): AgentConfig => ({ name, description, modelName: 'm' })

describe('CaseAgentAutocompleteDataSource', () => {
  const agents = [
    agent('Architect', 'Reviews the design'),
    agent('QA-Architect', 'Looks for test gaps'),
    agent('Writer', 'Writes the architecture notes'),
    agent('Dev'),
  ]
  const search = async (query: string, excluded: string[] = [], candidates = agents): Promise<string[]> => {
    const source = new CaseAgentAutocompleteDataSource(
      () => candidates,
      () => new Set(excluded)
    )
    return (await firstValueFrom(source.search(query))).map((item) => item.id)
  }

  it('matches the name or the description, whatever the letter case, name prefix first', async () => {
    expect(await search('arch')).toEqual(['Architect', 'QA-Architect', 'Writer'])
    expect(await search('TEST')).toEqual(['QA-Architect'])
  })

  it('leaves out the agents already invited', async () => {
    expect(await search('arch', ['Architect'])).toEqual(['QA-Architect', 'Writer'])
  })

  it('uses the name as the id and carries the description', async () => {
    const source = new CaseAgentAutocompleteDataSource(
      () => agents,
      () => new Set()
    )
    expect(await firstValueFrom(source.search('dev'))).toEqual([{ id: 'Dev', name: 'Dev', description: undefined }])
  })

  it('lists at most 20 suggestions', async () => {
    const many = Array.from({ length: 30 }, (_, i) => agent(`agent-${i}`))
    expect(await search('agent', [], many)).toHaveLength(MAX_AGENT_SUGGESTIONS)
  })
})
