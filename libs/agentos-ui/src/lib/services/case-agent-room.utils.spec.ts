import { leadingMentionOf, sameAgentNames, yieldFloorErrorMessage } from './case-agent-room.utils'

describe('leadingMentionOf', () => {
  it('reads the agent a message starts with, hyphens and underscores included', () => {
    expect(leadingMentionOf('@Architect what do you think?')).toBe('Architect')
    expect(leadingMentionOf('  @QA-Architect\nplease')).toBe('QA-Architect')
    expect(leadingMentionOf('@my_agent')).toBe('my_agent')
  })

  it('is null when the text does not start with a mention', () => {
    expect(leadingMentionOf('hello @Architect')).toBeNull()
    expect(leadingMentionOf('')).toBeNull()
  })

  it('does not take an email, or a word glued to the name, for a mention', () => {
    expect(leadingMentionOf('@Architect,')).toBeNull()
    expect(leadingMentionOf('@jane@acme.com')).toBeNull()
  })
})

describe('sameAgentNames', () => {
  it('compares the names whatever their order', () => {
    expect(sameAgentNames(['a', 'b'], ['b', 'a'])).toBe(true)
    expect(sameAgentNames([], [])).toBe(true)
  })

  it('tells an addition, a removal and a replacement', () => {
    expect(sameAgentNames(['a'], ['a', 'b'])).toBe(false)
    expect(sameAgentNames(['a', 'b'], ['a'])).toBe(false)
    expect(sameAgentNames(['a', 'b'], ['a', 'c'])).toBe(false)
  })
})

describe('yieldFloorErrorMessage', () => {
  it('says why, by status', () => {
    expect(yieldFloorErrorMessage(403)).toBe('Only a case admin can give the floor to an agent.')
    expect(yieldFloorErrorMessage(409)).toContain('already running')
    expect(yieldFloorErrorMessage(400)).toContain('not available')
  })

  it('prefers the message of the server on a 400', () => {
    expect(yieldFloorErrorMessage(400, "Agent 'X' is not available in this namespace")).toBe(
      "Agent 'X' is not available in this namespace"
    )
  })

  it('falls back to a generic message', () => {
    expect(yieldFloorErrorMessage(500)).toContain('could not be given')
    expect(yieldFloorErrorMessage(undefined)).toContain('could not be given')
  })
})
