import { TestBed } from '@angular/core/testing'
import { SkillControllerService, SkillExportService } from '@whoz-oss/agentos-api-client'
import { firstValueFrom, of, throwError } from 'rxjs'
import { SkillStateService } from './skill-state.service'

describe('SkillStateService.exportAsYaml', () => {
  let exportService: { exportAsYaml: jest.Mock }
  let service: SkillStateService

  beforeEach(() => {
    exportService = { exportAsYaml: jest.fn().mockReturnValue(of('name: deploy\n')) }
    TestBed.configureTestingModule({
      providers: [
        { provide: SkillControllerService, useValue: {} },
        { provide: SkillExportService, useValue: exportService },
      ],
    })
    service = TestBed.inject(SkillStateService)
  })

  it('delegates to SkillExportService with the skill id and returns its YAML', async () => {
    const yaml = await firstValueFrom(service.exportAsYaml('skill-1'))

    expect(exportService.exportAsYaml).toHaveBeenCalledTimes(1)
    expect(exportService.exportAsYaml).toHaveBeenCalledWith('skill-1')
    expect(yaml).toBe('name: deploy\n')
  })

  it('lets the failure of the export reach the caller', async () => {
    const failure = { status: 404 }
    exportService.exportAsYaml.mockReturnValue(throwError(() => failure))

    await expect(firstValueFrom(service.exportAsYaml('skill-1'))).rejects.toBe(failure)
  })
})
