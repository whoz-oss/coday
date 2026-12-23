import {
  BROADCAST_THRESHOLD,
  broadcastText,
  BTW_KEY,
  CANCEL_KEY,
  ComposerStatusContext,
  GUEST_STATE_TEXT,
  MENTION_AGENT_KEY,
  MENTION_KEY,
  NEW_LINE_KEY,
  OFF_KEY,
  resolveComposerStatus,
  SEND_KEY,
  SEND_KEY_NEWLINE_MODE,
} from './composer-status.utils'

const context = (overrides: Partial<ComposerStatusContext> = {}): ComposerStatusContext => ({
  enterKeyBehavior: 'send',
  ...overrides,
})

const thinking = { label: 'Thinking' }
const hand = { agentName: 'QA', count: 1 }

describe('resolveComposerStatus', () => {
  describe('the priority table, row by row', () => {
    it('1. an error takes the state slot and hides the hint, with Retry for a failed send', () => {
      expect(
        resolveComposerStatus(context({ error: { text: 'The message was not sent.', retryable: true }, room: true }))
      ).toEqual({ state: { kind: 'error', text: 'The message was not sent.', retry: true }, hint: null })
    })

    it('2. a blocking warning takes the state slot and hides the hint', () => {
      expect(resolveComposerStatus(context({ warning: 'Wait for the agent to finish', activity: thinking }))).toEqual({
        state: { kind: 'warning', text: 'Wait for the agent to finish' },
        hint: null,
      })
    })

    it('3. a recording shows the elapsed time and the keys that send and cancel', () => {
      expect(resolveComposerStatus(context({ recording: { elapsedMs: 65_000 }, activity: thinking }))).toEqual({
        state: { kind: 'recording', text: 'Recording · 01:05' },
        hint: {
          parts: [
            { key: SEND_KEY, label: 'send' },
            { key: CANCEL_KEY, label: 'cancel' },
          ],
        },
      })
    })

    it('4. the agent activity gets the /btw hint, except for a guest', () => {
      const activity = { label: 'Reading a.ts', detail: 'FILES__readFile' }
      expect(resolveComposerStatus(context({ activity, raisedHand: hand }))).toEqual({
        state: { kind: 'activity', text: 'Reading a.ts', activity },
        hint: { parts: [{ key: BTW_KEY, label: 'side question' }] },
      })
      expect(resolveComposerStatus(context({ activity, raisedHand: hand, guest: true }))?.hint).toBeNull()
    })

    it('5. a raised hand names the agent and offers to give the floor', () => {
      expect(
        resolveComposerStatus(context({ raisedHand: { agentName: 'QA-Architect', count: 1 }, team: true }))
      ).toEqual({
        state: { kind: 'hand', text: 'QA-Architect raised a hand' },
        hint: { parts: [{ key: '@QA-Architect', label: 'give the floor' }] },
      })
    })

    it('6. a guest is told that the case is for people only, without a hint', () => {
      expect(resolveComposerStatus(context({ guest: true, team: true }))).toEqual({
        state: { kind: 'guest', text: GUEST_STATE_TEXT },
        hint: null,
      })
    })

    it('7. a room only hints at @agent', () => {
      expect(resolveComposerStatus(context({ room: true }))).toEqual({
        state: null,
        hint: { parts: [{ key: MENTION_AGENT_KEY, label: 'to get a reply' }] },
      })
    })

    it('8. a team only hints at @', () => {
      expect(resolveComposerStatus(context({ team: true }))).toEqual({
        state: null,
        hint: { parts: [{ key: MENTION_KEY, label: 'agent or teammate' }] },
      })
    })

    it('9. otherwise, on a pointer device, the keys of the field', () => {
      expect(resolveComposerStatus(context())).toEqual({
        state: null,
        hint: {
          parts: [
            { key: SEND_KEY, label: 'send' },
            { key: NEW_LINE_KEY, label: 'new line' },
          ],
        },
      })
    })
  })

  describe('precedence', () => {
    it('an info about the last send takes the state slot after a warning and before a recording', () => {
      expect(resolveComposerStatus(context({ info: 'It went to the team', room: true }))).toEqual({
        state: { kind: 'info', text: 'It went to the team' },
        hint: null,
      })
      expect(resolveComposerStatus(context({ info: 'info', warning: 'wait' }))?.state?.kind).toBe('warning')
      expect(
        resolveComposerStatus(context({ info: 'info', error: { text: 'boom', retryable: false } }))?.state?.kind
      ).toBe('error')
      expect(resolveComposerStatus(context({ info: 'info', recording: { elapsedMs: 0 } }))?.state?.kind).toBe('info')
    })

    it('a room or a team hints at /off when a message reaches an agent by default', () => {
      const offHint = { parts: [{ key: OFF_KEY, label: 'team only' }] }
      expect(resolveComposerStatus(context({ room: true, defaultAgent: true }))).toEqual({ state: null, hint: offHint })
      expect(resolveComposerStatus(context({ team: true, defaultAgent: true }))).toEqual({ state: null, hint: offHint })
      expect(resolveComposerStatus(context({ room: true, defaultAgent: false }))?.hint?.parts[0]?.key).toBe(
        MENTION_AGENT_KEY
      )
    })
    it('an error beats a warning, a recording and an activity', () => {
      const status = resolveComposerStatus(
        context({
          error: { text: 'boom', retryable: false },
          warning: 'wait',
          recording: { elapsedMs: 0 },
          activity: thinking,
        })
      )
      expect(status?.state?.kind).toBe('error')
    })

    it('a warning beats a recording, and a recording beats an activity', () => {
      expect(resolveComposerStatus(context({ warning: 'wait', recording: { elapsedMs: 0 } }))?.state?.kind).toBe(
        'warning'
      )
      expect(resolveComposerStatus(context({ recording: { elapsedMs: 0 }, activity: thinking }))?.state?.kind).toBe(
        'recording'
      )
    })

    it('an activity beats a raised hand, and a raised hand beats the guest state', () => {
      expect(resolveComposerStatus(context({ activity: thinking, raisedHand: hand, guest: true }))?.state?.kind).toBe(
        'activity'
      )
      expect(resolveComposerStatus(context({ raisedHand: hand, guest: true }))?.state?.kind).toBe('hand')
    })

    it('a team gives the @ hint and not the room hint', () => {
      expect(resolveComposerStatus(context({ team: true }))?.hint?.parts[0]?.key).toBe(MENTION_KEY)
      expect(resolveComposerStatus(context({ room: true }))?.hint?.parts[0]?.key).toBe(MENTION_AGENT_KEY)
    })
  })

  describe('the @all broadcast notice (row 4 of the table)', () => {
    const teamHint = { parts: [{ key: MENTION_KEY, label: 'agent or teammate' }] }

    it('is announced above the threshold, with the team hint', () => {
      expect(BROADCAST_THRESHOLD).toBe(10)
      expect(resolveComposerStatus(context({ broadcast: { count: 11 }, team: true }))).toEqual({
        state: { kind: 'broadcast', text: '@all will notify a large number of people (11)' },
        hint: teamHint,
      })
      expect(broadcastText(11)).toBe('@all will notify a large number of people (11)')
    })

    it('is absent at the threshold, where only the team hint remains', () => {
      expect(resolveComposerStatus(context({ broadcast: { count: 10 }, team: true }))).toEqual({
        state: null,
        hint: teamHint,
      })
    })

    it('is absent when the draft does not mention @all', () => {
      expect(resolveComposerStatus(context({ broadcast: null, team: true }))?.state).toBeNull()
    })

    it('gives way to an error, a warning and a recording', () => {
      const broadcast = { count: 30 }
      expect(
        resolveComposerStatus(context({ broadcast, error: { text: 'boom', retryable: false }, team: true }))?.state
          ?.kind
      ).toBe('error')
      expect(resolveComposerStatus(context({ broadcast, warning: 'wait', team: true }))?.state?.kind).toBe('warning')
      expect(resolveComposerStatus(context({ broadcast, recording: { elapsedMs: 0 }, team: true }))?.state?.kind).toBe(
        'recording'
      )
    })

    it('wins over an activity, a raised hand and the guest state', () => {
      const broadcast = { count: 30 }
      expect(
        resolveComposerStatus(context({ broadcast, activity: thinking, raisedHand: hand, team: true }))?.state?.kind
      ).toBe('broadcast')
      expect(resolveComposerStatus(context({ broadcast, raisedHand: hand, team: true }))?.state?.kind).toBe('broadcast')
    })

    it('has no hint for a guest', () => {
      expect(resolveComposerStatus(context({ broadcast: { count: 30 }, guest: true, team: true }))).toEqual({
        state: { kind: 'broadcast', text: '@all will notify a large number of people (30)' },
        hint: null,
      })
    })
  })

  describe('variants', () => {
    it('an error without text is no error', () => {
      expect(resolveComposerStatus(context({ error: { text: '', retryable: true }, touch: true }))).toBeNull()
    })

    it('offers Retry only for a retryable error', () => {
      expect(resolveComposerStatus(context({ error: { text: 'x', retryable: false } }))?.state?.retry).toBe(false)
      expect(resolveComposerStatus(context({ error: { text: 'x', retryable: true } }))?.state?.retry).toBe(true)
    })

    it('says how many hands are up when there are several', () => {
      expect(resolveComposerStatus(context({ raisedHand: { agentName: 'QA', count: 3 } }))?.state?.text).toBe(
        '3 hands raised'
      )
    })

    it('hides the give-the-floor hint from a guest', () => {
      const status = resolveComposerStatus(context({ raisedHand: hand, guest: true }))
      expect(status?.state?.kind).toBe('hand')
      expect(status?.hint).toBeNull()
    })

    it('hides the key hints on a touch device, but keeps /btw and the @ hints', () => {
      expect(resolveComposerStatus(context({ touch: true, recording: { elapsedMs: 0 } }))?.hint).toBeNull()
      expect(resolveComposerStatus(context({ touch: true, activity: thinking }))?.hint?.parts[0]?.key).toBe(BTW_KEY)
      expect(resolveComposerStatus(context({ touch: true, room: true }))?.hint).not.toBeNull()
      expect(resolveComposerStatus(context({ touch: true, team: true }))?.hint).not.toBeNull()
    })

    it('names Ctrl/Cmd+Enter as the key that sends when Enter adds a new line', () => {
      expect(resolveComposerStatus(context({ enterKeyBehavior: 'newline' }))?.hint?.parts).toEqual([
        { key: SEND_KEY_NEWLINE_MODE, label: 'send' },
        { key: SEND_KEY, label: 'new line' },
      ])
      expect(
        resolveComposerStatus(context({ enterKeyBehavior: 'newline', recording: { elapsedMs: 0 } }))?.hint?.parts[0]
      ).toEqual({ key: SEND_KEY_NEWLINE_MODE, label: 'send' })
    })
  })

  it('returns null when there is neither a state nor a hint (touch, solo, idle)', () => {
    expect(resolveComposerStatus(context({ touch: true }))).toBeNull()
  })
})
