import { FactoryRun } from '../../core/models'
import {
  RUN_STATUS_LABELS,
  RUN_STATUS_OPTIONS,
  STATUS_FILTER_STORAGE_KEY,
  nextStatusSelection,
  readStoredStatusFilter,
  runStatusKey,
  writeStoredStatusFilter,
} from './run-status-filter'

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

describe('status selection persistence', () => {
  beforeEach(() => localStorage.clear())

  it('reads known unique statuses in chip order and rejects invalid data', () => {
    expect(readStoredStatusFilter()).toEqual([])
    for (const raw of ['[]', '{oops', '{"a":1}', '"running"']) {
      localStorage.setItem(STATUS_FILTER_STORAGE_KEY, raw)
      expect(readStoredStatusFilter()).toEqual([])
    }
    localStorage.setItem(STATUS_FILTER_STORAGE_KEY, '["failed","running"]')
    expect(readStoredStatusFilter()).toEqual(['running', 'failed'])
    localStorage.setItem(STATUS_FILTER_STORAGE_KEY, '["running","bogus","running",3]')
    expect(readStoredStatusFilter()).toEqual(['running'])
  })

  it('writes normalized values and removes the empty selection', () => {
    writeStoredStatusFilter(['failed', 'running', 'running'])
    expect(localStorage.getItem(STATUS_FILTER_STORAGE_KEY)).toBe('["running","failed"]')
    writeStoredStatusFilter([])
    expect(localStorage.getItem(STATUS_FILTER_STORAGE_KEY)).toBeNull()
  })

  it('tolerates storage exceptions', () => {
    const get = jest.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('denied')
    })
    const set = jest.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('denied')
    })
    const remove = jest.spyOn(Storage.prototype, 'removeItem').mockImplementation(() => {
      throw new Error('denied')
    })
    try {
      expect(readStoredStatusFilter()).toEqual([])
      expect(() => writeStoredStatusFilter(['running'])).not.toThrow()
      expect(() => writeStoredStatusFilter([])).not.toThrow()
    } finally {
      get.mockRestore()
      set.mockRestore()
      remove.mockRestore()
    }
  })

  it('handles All, multiple selections, and hidden Destroyed', () => {
    expect(nextStatusSelection(['all', 'running'], [], [], true)).toEqual(['running'])
    expect(nextStatusSelection(['failed', 'running'], ['running'], ['running'], true)).toEqual(['running', 'failed'])
    expect(nextStatusSelection(['all', 'running'], ['running'], ['running'], true)).toEqual([])
    expect(nextStatusSelection([], ['running'], ['running'], true)).toEqual([])
    expect(nextStatusSelection([], [], [], true)).toEqual([])
    expect(nextStatusSelection(['all', 'running'], [], ['destroyed'], false)).toEqual(['running', 'destroyed'])
    expect(nextStatusSelection(['all', 'running'], ['running'], ['running', 'destroyed'], false)).toEqual([])
    expect(nextStatusSelection([], [], ['destroyed'], false)).toEqual(['destroyed'])
  })
})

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
