import { parentRunStatusTone } from './parent-run-status'

describe('parentRunStatusTone', () => {
  it.each([
    ['completed', 'success'],
    ['failed', 'failed'],
    ['waiting_human', 'waiting'],
    ['waiting_human_escalation', 'waiting'],
    ['running', 'running'],
    ['something-new', 'running'],
  ])('maps %s to %s', (status, tone) => {
    expect(parentRunStatusTone(status)).toBe(tone)
  })
})
