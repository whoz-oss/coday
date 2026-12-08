import { TestBed } from '@angular/core/testing'
import { signal } from '@angular/core'
import { Case, CaseControllerService } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { CaseStateService } from './case-state.service'
import { CaseTitleStateService } from './case-title-state.service'

describe('CaseTitleStateService', () => {
  const ID = '0b6f3f5e-3c1a-4a43-9a6e-7d0c5b1f2a11'
  const OTHER = '9c1d2e3f-4a5b-4c6d-8e7f-a1b2c3d4e5f6'
  let cases: ReturnType<typeof signal<Case[]>>
  let getByIdCase: jest.Mock

  function make(): CaseTitleStateService {
    cases = signal<Case[]>([])
    getByIdCase = jest.fn()
    TestBed.configureTestingModule({
      providers: [
        { provide: CaseStateService, useValue: { cases } },
        { provide: CaseControllerService, useValue: { getByIdCase } },
      ],
    })
    return TestBed.inject(CaseTitleStateService)
  }

  afterEach(() => TestBed.resetTestingModule())

  it('knows the title of a case of the loaded list without any request', () => {
    const service = make()
    cases.set([{ id: ID, title: 'Billing migration' } as Case])

    expect(service.titleOf(ID)()).toEqual({ state: 'known', title: 'Billing migration' })
    expect(getByIdCase).not.toHaveBeenCalled()
  })

  it('is pending, then known, for a case the list does not hold', () => {
    const service = make()
    const answer = new Subject<Case>()
    getByIdCase.mockReturnValue(answer)

    const title = service.titleOf(ID)
    expect(title()).toEqual({ state: 'pending' })

    answer.next({ id: ID, title: 'Fetched', removed: false } as Case)

    expect(title()).toEqual({ state: 'known', title: 'Fetched' })
    expect(getByIdCase).toHaveBeenCalledWith(ID)
  })

  it('asks once for two references to the same unknown case, whatever the case of the id', () => {
    const service = make()
    getByIdCase.mockReturnValue(new Subject<Case>())

    service.titleOf(ID)
    service.titleOf(ID)
    service.titleOf(ID.toUpperCase())

    expect(getByIdCase).toHaveBeenCalledTimes(1)
  })

  it('asks once per unknown case', () => {
    const service = make()
    getByIdCase.mockReturnValue(new Subject<Case>())

    service.titleOf(ID)
    service.titleOf(OTHER)

    expect(getByIdCase).toHaveBeenCalledTimes(2)
  })

  it('is unavailable when the server refuses (404: missing, or not readable by this reader)', () => {
    const service = make()
    getByIdCase.mockReturnValue(throwError(() => ({ status: 404 })))

    expect(service.titleOf(ID)()).toEqual({ state: 'unavailable' })
  })

  it('is unavailable for a removed case', () => {
    const service = make()
    getByIdCase.mockReturnValue(of({ id: ID, title: 'Gone', removed: true } as Case))

    expect(service.titleOf(ID)()).toEqual({ state: 'unavailable' })
  })

  it('follows a rename of the list, which wins over what was fetched', () => {
    const service = make()
    getByIdCase.mockReturnValue(of({ id: ID, title: 'Fetched', removed: false } as Case))
    const title = service.titleOf(ID)
    expect(title()).toEqual({ state: 'known', title: 'Fetched' })

    cases.set([{ id: ID, title: 'Renamed' } as Case])

    expect(title()).toEqual({ state: 'known', title: 'Renamed' })
  })

  it('never asks again once answered, even after a failure', () => {
    const service = make()
    getByIdCase.mockReturnValue(throwError(() => ({ status: 404 })))

    service.titleOf(ID)
    service.titleOf(ID)

    expect(getByIdCase).toHaveBeenCalledTimes(1)
  })
})
