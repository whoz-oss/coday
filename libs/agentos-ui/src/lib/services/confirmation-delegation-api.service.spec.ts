import { HttpClient } from '@angular/common/http'
import { TestBed } from '@angular/core/testing'
import { Configuration } from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { ConfirmationDelegationApiService } from './confirmation-delegation-api.service'

describe('ConfirmationDelegationApiService', () => {
  let http: { get: jest.Mock; put: jest.Mock }
  let service: ConfirmationDelegationApiService

  beforeEach(() => {
    http = { get: jest.fn().mockReturnValue(of({})), put: jest.fn().mockReturnValue(of({})) }
    TestBed.configureTestingModule({
      providers: [
        { provide: HttpClient, useValue: http },
        { provide: Configuration, useValue: { basePath: 'http://agentos' } },
      ],
    })
    service = TestBed.inject(ConfirmationDelegationApiService)
  })

  afterEach(() => TestBed.resetTestingModule())

  it('asks the server whether the caller may answer the pending confirmation', () => {
    service.answerability('c-1', 'p-1').subscribe()

    expect(http.get).toHaveBeenCalledWith('http://agentos/api/cases/c-1/confirmations/p-1/answerability')
  })

  it('sets the case setting with a PUT of the whole setting', () => {
    service.setCaseDelegation('c-1', { mode: 'ALLOW', allowedTools: ['GITHUB__*'] }).subscribe()

    expect(http.put).toHaveBeenCalledWith('http://agentos/api/cases/c-1/confirmation-delegation', {
      confirmationDelegation: { mode: 'ALLOW', allowedTools: ['GITHUB__*'] },
    })
  })

  it('removes the case setting with a null value', () => {
    service.setCaseDelegation('c-1', null).subscribe()

    expect(http.put).toHaveBeenCalledWith('http://agentos/api/cases/c-1/confirmation-delegation', {
      confirmationDelegation: null,
    })
  })
})
