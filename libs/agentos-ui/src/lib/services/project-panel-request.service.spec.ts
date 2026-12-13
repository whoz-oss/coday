import { TestBed } from '@angular/core/testing'
import { ProjectPanelRequestService } from './project-panel-request.service'

describe('ProjectPanelRequestService', () => {
  let service: ProjectPanelRequestService

  beforeEach(() => {
    TestBed.configureTestingModule({})
    service = TestBed.inject(ProjectPanelRequestService)
  })

  it('has nothing pending at first', () => {
    expect(service.pending()).toBeNull()
  })

  it('keeps the last request, and forgets it once cleared', () => {
    service.request('p-1', 'members')
    service.request('p-2', 'files')

    expect(service.pending()).toEqual({ projectId: 'p-2', panel: 'files' })

    service.clear()

    expect(service.pending()).toBeNull()
  })
})
