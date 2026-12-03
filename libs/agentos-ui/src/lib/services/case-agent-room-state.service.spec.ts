import { TestBed } from '@angular/core/testing'
import { of } from 'rxjs'
import { CaseAgentRoomApiService } from './case-agent-room-api.service'
import { CaseAgentRoomStateService } from './case-agent-room-state.service'

describe('CaseAgentRoomStateService', () => {
  let api: {
    listAgents: jest.Mock
    updateAgents: jest.Mock
    listHandRaises: jest.Mock
    dismissHandRaise: jest.Mock
    yieldFloor: jest.Mock
  }
  let state: CaseAgentRoomStateService

  beforeEach(() => {
    api = {
      listAgents: jest.fn().mockReturnValue(of([{ name: 'Architect' }])),
      updateAgents: jest.fn().mockReturnValue(of([{ name: 'QA' }])),
      listHandRaises: jest.fn().mockReturnValue(of([])),
      dismissHandRaise: jest.fn().mockReturnValue(of(undefined)),
      yieldFloor: jest.fn().mockReturnValue(of(undefined)),
    }
    TestBed.configureTestingModule({ providers: [{ provide: CaseAgentRoomApiService, useValue: api }] })
    state = TestBed.inject(CaseAgentRoomStateService)
  })

  afterEach(() => TestBed.resetTestingModule())

  it('hands every call to the API layer and returns what it answers', () => {
    const received: unknown[] = []
    state.listAgents('c-1').subscribe((r) => received.push(r))
    state.updateAgents('c-1', ['QA']).subscribe((r) => received.push(r))
    state.listHandRaises('c-1').subscribe((r) => received.push(r))
    state.dismissHandRaise('c-1', 'QA').subscribe()
    state.yieldFloor('c-1', 'QA').subscribe()

    expect(api.listAgents).toHaveBeenCalledWith('c-1')
    expect(api.updateAgents).toHaveBeenCalledWith('c-1', ['QA'])
    expect(api.listHandRaises).toHaveBeenCalledWith('c-1')
    expect(api.dismissHandRaise).toHaveBeenCalledWith('c-1', 'QA')
    expect(api.yieldFloor).toHaveBeenCalledWith('c-1', 'QA')
    expect(received).toEqual([[{ name: 'Architect' }], [{ name: 'QA' }], []])
  })
})
