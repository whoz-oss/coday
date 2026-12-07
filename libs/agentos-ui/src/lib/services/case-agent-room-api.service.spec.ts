import { HttpClient } from '@angular/common/http'
import { TestBed } from '@angular/core/testing'
import { Configuration } from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { CaseAgentRoomApiService } from './case-agent-room-api.service'

describe('CaseAgentRoomApiService', () => {
  let http: { get: jest.Mock; put: jest.Mock; post: jest.Mock; delete: jest.Mock }
  let service: CaseAgentRoomApiService

  beforeEach(() => {
    http = {
      get: jest.fn().mockReturnValue(of([])),
      put: jest.fn().mockReturnValue(of([])),
      post: jest.fn().mockReturnValue(of(undefined)),
      delete: jest.fn().mockReturnValue(of(undefined)),
    }
    TestBed.configureTestingModule({
      providers: [
        { provide: HttpClient, useValue: http },
        { provide: Configuration, useValue: { basePath: 'http://agentos' } },
      ],
    })
    service = TestBed.inject(CaseAgentRoomApiService)
  })

  afterEach(() => TestBed.resetTestingModule())

  it('reads the invited agents of the case, under the configured base path', () => {
    const agents = [{ name: 'Architect', description: 'Reviews the design' }]
    http.get.mockReturnValue(of(agents))
    let received: unknown

    service.listAgents('c-1').subscribe((r) => (received = r))

    expect(http.get).toHaveBeenCalledWith('http://agentos/api/cases/c-1/agents')
    expect(received).toEqual(agents)
  })

  it('replaces the invited agents with the names given, and answers the new list', () => {
    http.put.mockReturnValue(of([{ name: 'Architect' }]))
    let received: unknown

    service.updateAgents('c-1', ['Architect']).subscribe((r) => (received = r))

    expect(http.put).toHaveBeenCalledWith('http://agentos/api/cases/c-1/agents', { agentNames: ['Architect'] })
    expect(received).toEqual([{ name: 'Architect' }])
  })

  it('reads the hands raised', () => {
    service.listHandRaises('c-1').subscribe()

    expect(http.get).toHaveBeenCalledWith('http://agentos/api/cases/c-1/hand-raises')
  })

  it('dismisses a hand with a DELETE on the agent, its name encoded', () => {
    service.dismissHandRaise('c-1', 'QA Architect/2').subscribe()

    expect(http.delete).toHaveBeenCalledWith('http://agentos/api/cases/c-1/hand-raises/QA%20Architect%2F2')
  })

  it('gives the floor with a POST of an empty body on the yield-floor of the agent', () => {
    service.yieldFloor('c-1', 'QA-Architect').subscribe()

    expect(http.post).toHaveBeenCalledWith('http://agentos/api/cases/c-1/hand-raises/QA-Architect/yield-floor', {})
  })
})
