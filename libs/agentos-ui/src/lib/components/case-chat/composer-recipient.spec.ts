import { hasOffPrefix, RecipientInput, resolveRecipient, stripOffPrefix } from './composer-recipient'

const base: RecipientInput = {
  text: 'hello',
  room: true,
  shared: false,
  canAddressAgents: true,
  running: false,
  choice: { kind: 'auto' },
  pickedAgent: null,
  invitedAgents: [],
  knownAgents: new Set(),
  memberHandles: [],
  lastAgent: null,
  defaultAgent: null,
}

const resolve = (overrides: Partial<RecipientInput>) => resolveRecipient({ ...base, ...overrides })

describe('resolveRecipient', () => {
  it('is solo outside a room, whatever the text', () => {
    expect(resolve({ room: false, lastAgent: 'Archay', text: '/off hi' })).toEqual({ kind: 'solo' })
  })

  it('is locked on the team for who cannot address agents, even with @Agent and a last agent', () => {
    expect(resolve({ canAddressAgents: false, lastAgent: 'Archay', text: '@Archay hi' })).toEqual({
      kind: 'team',
      reason: 'locked',
    })
  })

  it('sends /off to the team, and /off alone too', () => {
    expect(resolve({ text: '/off hello', lastAgent: 'Archay' })).toEqual({ kind: 'team', reason: 'off' })
    expect(resolve({ text: '/off', lastAgent: 'Archay' })).toEqual({ kind: 'team', reason: 'off' })
    expect(resolve({ text: '  /off\nhello', lastAgent: 'Archay' })).toEqual({ kind: 'team', reason: 'off' })
  })

  it('does not take /offer for /off', () => {
    expect(resolve({ text: '/offer', lastAgent: 'Archay' })).toEqual({ kind: 'command', agentName: 'Archay' })
  })

  it('goes to the team while a turn runs, beating a mention and the last agent', () => {
    expect(
      resolve({ running: true, text: '@Archay hi', knownAgents: new Set(['Archay']), lastAgent: 'Archay' })
    ).toEqual({ kind: 'team', reason: 'running' })
  })

  it('/off beats a running turn', () => {
    expect(resolve({ running: true, text: '/off hi' })).toEqual({ kind: 'team', reason: 'off' })
  })

  it('keeps a /prompt a command while a turn runs: it is not a message to the team, so it cannot be sent', () => {
    expect(resolve({ running: true, text: '/review this', lastAgent: 'Archay' })).toEqual({
      kind: 'command',
      agentName: 'Archay',
    })
  })

  it('treats a /prompt as a command, with the agent it would reach', () => {
    expect(resolve({ text: '/review this', lastAgent: 'Archay' })).toEqual({ kind: 'command', agentName: 'Archay' })
    expect(resolve({ text: '/review this', defaultAgent: 'Coday' })).toEqual({ kind: 'command', agentName: 'Coday' })
    expect(resolve({ text: '/review this' })).toEqual({ kind: 'command', agentName: null })
  })

  it('addresses a leading agent that is picked, invited or known', () => {
    const agent = (agentName: string) => ({ kind: 'agent', agentName, source: 'mention' })
    expect(resolve({ text: '@Picked hi', pickedAgent: 'Picked', lastAgent: 'Archay' })).toEqual(agent('Picked'))
    expect(resolve({ text: '@Invited hi', invitedAgents: ['Invited'], lastAgent: 'Archay' })).toEqual(agent('Invited'))
    expect(resolve({ text: '@Known hi', knownAgents: new Set(['Known']), lastAgent: 'Archay' })).toEqual(agent('Known'))
  })

  describe('an agent named all', () => {
    const team = { kind: 'team', reason: 'member' }

    it('is never addressed by @all in a shared case: it is a message to every member', () => {
      expect(resolve({ shared: true, text: '@all hi', invitedAgents: ['all'], lastAgent: 'Archay' })).toEqual(team)
      expect(resolve({ shared: true, text: '@ALL hi', knownAgents: new Set(['all']) })).toEqual(team)
      expect(resolve({ shared: true, text: '@all hi', pickedAgent: 'all' })).toEqual(team)
    })

    it('is still addressed in a room that is not shared', () => {
      expect(resolve({ shared: false, text: '@all hi', invitedAgents: ['all'] })).toEqual({
        kind: 'agent',
        agentName: 'all',
        source: 'mention',
      })
    })

    it('does not stop another agent from being addressed in a shared case', () => {
      expect(resolve({ shared: true, text: '@Architect hi', invitedAgents: ['Architect'] })).toEqual({
        kind: 'agent',
        agentName: 'Architect',
        source: 'mention',
      })
    })
  })

  it('sends a leading @member to the team', () => {
    expect(resolve({ text: '@bob hi', memberHandles: ['bob'], lastAgent: 'Archay' })).toEqual({
      kind: 'team',
      reason: 'member',
    })
  })

  it('prefers an agent picked in the suggestions to a member of the same handle', () => {
    expect(resolve({ text: '@bob hi', pickedAgent: 'bob', memberHandles: ['bob'] })).toEqual({
      kind: 'agent',
      agentName: 'bob',
      source: 'mention',
    })
  })

  it('sends a leading @X that is neither an agent nor a member to the team', () => {
    expect(resolve({ text: '@Stranger hi', lastAgent: 'Archay' })).toEqual({ kind: 'team', reason: 'unknown-mention' })
  })

  it('ignores a mention that is not leading', () => {
    expect(resolve({ text: 'hi @Known', knownAgents: new Set(['Known']), lastAgent: 'Archay' })).toEqual({
      kind: 'agent',
      agentName: 'Archay',
      source: 'last',
    })
  })

  it('follows the choice of the pill', () => {
    expect(resolve({ choice: { kind: 'team' }, lastAgent: 'Archay' })).toEqual({ kind: 'team', reason: 'team-only' })
    expect(resolve({ choice: { kind: 'agent', agentName: 'Coday' }, lastAgent: 'Archay' })).toEqual({
      kind: 'agent',
      agentName: 'Coday',
      source: 'picked',
    })
  })

  it('lets a leading @agent beat the Team only choice for that message', () => {
    expect(resolve({ choice: { kind: 'team' }, text: '@Known hi', knownAgents: new Set(['Known']) })).toEqual({
      kind: 'agent',
      agentName: 'Known',
      source: 'mention',
    })
  })

  it('goes to the agent of the last turn, else the default agent, else the team', () => {
    expect(resolve({ lastAgent: 'Archay', defaultAgent: 'Coday' })).toEqual({
      kind: 'agent',
      agentName: 'Archay',
      source: 'last',
    })
    expect(resolve({ defaultAgent: 'Coday' })).toEqual({ kind: 'agent', agentName: 'Coday', source: 'default' })
    expect(resolve({})).toEqual({ kind: 'team', reason: 'no-agent' })
  })
})

describe('hasOffPrefix / stripOffPrefix', () => {
  it('detects /off only as a whole word at the start', () => {
    expect(hasOffPrefix('/off hi')).toBe(true)
    expect(hasOffPrefix('/off')).toBe(true)
    expect(hasOffPrefix('hi /off')).toBe(false)
    expect(hasOffPrefix('/offer')).toBe(false)
  })

  it('removes the /off and the whitespace after it', () => {
    expect(stripOffPrefix('/off hello there')).toBe('hello there')
    expect(stripOffPrefix('  /off\n\nhello')).toBe('hello')
    expect(stripOffPrefix('/off')).toBe('')
  })

  it('leaves any other text unchanged', () => {
    expect(stripOffPrefix('/offer hi')).toBe('/offer hi')
    expect(stripOffPrefix('hello /off')).toBe('hello /off')
  })
})
