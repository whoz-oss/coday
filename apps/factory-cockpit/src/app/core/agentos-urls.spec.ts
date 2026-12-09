import { buildAgentOsNamespaceUrl } from './factory.store'

describe('buildAgentOsNamespaceUrl', () => {
  it('builds the AgentOS namespace home URL', () => {
    expect(buildAgentOsNamespaceUrl('ns-1')).toBe('/agentos/home?ns=ns-1')
  })

  it('URL-encodes the namespace id', () => {
    expect(buildAgentOsNamespaceUrl('a b&c')).toBe('/agentos/home?ns=a+b%26c')
  })
})
