import { FactoryRun } from '../../core/models'
import { RUN_STATUS_LABELS, RUN_STATUS_OPTIONS, runStatusKey } from './run-status-filter'

function run(status: FactoryRun['status'], cardState?: NonNullable<FactoryRun['run']>['cardState']): FactoryRun {
  return {
    id: 'wf-1',
    governed: true,
    title: 'Run',
    project: 'ns',
    status,
    costUsd: 0,
    durationSec: 0,
    tokens: 0,
    phases: [],
    run: {
      id: 'wf-1',
      workflow: 'wf',
      status: 'running',
      cardState,
      goal: '',
      costUsd: 0,
      durationSec: 0,
      tokens: 0,
      phases: [],
    },
  }
}

describe('RUN_STATUS_LABELS', () => {
  it('exposes the label of every filter option', () => {
    for (const option of RUN_STATUS_OPTIONS) expect(RUN_STATUS_LABELS[option.value]).toBe(option.label)
    expect(RUN_STATUS_LABELS.pending).toBe('Waiting')
    expect(RUN_STATUS_LABELS.waiting_human).toBe('Waiting for human')
    expect(RUN_STATUS_LABELS.destroyed).toBe('Destroyed')
  })
})

describe('runStatusKey', () => {
  it('uses the card state of a live run', () => {
    expect(runStatusKey(run('working', 'failed'))).toBe('failed')
  })

  it('lets destroyed win over the card state', () => {
    expect(runStatusKey(run('destroyed', 'running'))).toBe('destroyed')
  })

  it('defaults to pending (waiting) when the card state is absent', () => {
    expect(runStatusKey(run('working'))).toBe('pending')
    expect(runStatusKey({ ...run('working'), run: undefined })).toBe('pending')
  })
})
