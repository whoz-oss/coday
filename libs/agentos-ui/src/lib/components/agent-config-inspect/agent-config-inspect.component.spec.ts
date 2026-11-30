import { Directive, input } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router, RouterLink } from '@angular/router'
import { AgentConfigControllerService, AgentConfigExportService, AgentDefinition } from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { downloadTextFile } from '../../utils/download-text-file'
import { AgentConfigInspectComponent } from './agent-config-inspect.component'

jest.mock('../../utils/download-text-file', () => ({ downloadTextFile: jest.fn() }))

/** Stands in for RouterLink: these specs do not navigate, and the real one needs a full router. */
// eslint-disable-next-line @angular-eslint/directive-selector -- must match the selector of the directive it replaces
@Directive({ selector: 'a[routerLink]' })
class RouterLinkStubDirective {
  readonly routerLink = input<unknown>()
}

/**
 * The read-only agent view offers the same YAML export as the edit form. The "Edit config" link is always shown
 * there, so the button follows it (D1); a refusal that still happens is shown inline.
 */
describe('AgentConfigInspectComponent (YAML export)', () => {
  let controller: { getDefinitionAgentConfig: jest.Mock }
  let exportService: { exportAsYaml: jest.Mock }
  let fixture: ComponentFixture<AgentConfigInspectComponent>

  const definition = {
    name: 'Reviewer',
    resolvedModelApiName: 'gpt-4o',
    resolvedProviderName: 'OpenAI',
    executionMode: 'SIMPLE',
    tools: [],
    skills: [],
  } as unknown as AgentDefinition

  function configure(getDefinition: jest.Mock): void {
    controller = { getDefinitionAgentConfig: getDefinition }
    exportService = { exportAsYaml: jest.fn().mockReturnValue(of('name: Reviewer\n')) }
    TestBed.configureTestingModule({
      imports: [AgentConfigInspectComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: { snapshot: { params: { namespaceId: 'ns-1', agentConfigId: 'agent-1' } } },
        },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: AgentConfigControllerService, useValue: controller },
        { provide: AgentConfigExportService, useValue: exportService },
      ],
    })
    TestBed.overrideComponent(AgentConfigInspectComponent, {
      remove: { imports: [RouterLink] },
      add: { imports: [RouterLinkStubDirective] },
    })
    fixture = TestBed.createComponent(AgentConfigInspectComponent)
    fixture.detectChanges()
  }

  function render(): HTMLElement {
    configure(jest.fn().mockReturnValue(of(definition)))
    return fixture.nativeElement as HTMLElement
  }

  const exportButton = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('button')).find((button) => /Export/.test(button.textContent ?? ''))
  const notices = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('ds-notice')).map((notice) => notice.textContent?.trim())

  beforeEach(() => jest.mocked(downloadTextFile).mockClear())

  it('loads the resolved definition by id and offers the export once it is there', () => {
    const root = render()

    expect(controller.getDefinitionAgentConfig).toHaveBeenCalledWith('agent-1')
    expect(exportButton(root)?.textContent?.trim()).toBe('Export as YAML')
    expect(exportButton(root)?.getAttribute('type')).toBe('button')
  })

  it('offers no export while the definition is not loaded', () => {
    configure(jest.fn().mockReturnValue(throwError(() => ({ status: 500 }))))

    expect(exportButton(fixture.nativeElement)).toBeUndefined()
    expect(fixture.nativeElement.textContent).toContain('Failed to load agent definition.')
  })

  it('exports the config by id and downloads it as <name>.yaml', () => {
    const root = render()

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(exportService.exportAsYaml).toHaveBeenCalledWith('agent-1')
    expect(downloadTextFile).toHaveBeenCalledWith('name: Reviewer\n', 'Reviewer.yaml')
    expect(notices(root)).toEqual([])
  })

  it.each([403, 404])('explains that edit rights are needed when the export is refused with %s', (status) => {
    const root = render()
    exportService.exportAsYaml.mockReturnValue(throwError(() => ({ status })))

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(notices(root)).toEqual(['Exporting this agent config as YAML requires edit rights on it.'])
    expect(downloadTextFile).not.toHaveBeenCalled()
    expect(exportButton(root)!.disabled).toBe(false)
  })

  it('asks to try again when the export fails for another reason', () => {
    const root = render()
    exportService.exportAsYaml.mockReturnValue(throwError(() => ({ status: 500 })))

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(notices(root)).toEqual(['Exporting this agent config as YAML failed. Try again.'])
    expect(downloadTextFile).not.toHaveBeenCalled()
  })

  it('clears the previous failure when the export is retried', () => {
    const root = render()
    exportService.exportAsYaml.mockReturnValueOnce(throwError(() => ({ status: 500 })))
    exportButton(root)!.click()
    fixture.detectChanges()
    expect(notices(root)).toHaveLength(1)

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(notices(root)).toEqual([])
    expect(downloadTextFile).toHaveBeenCalledWith('name: Reviewer\n', 'Reviewer.yaml')
  })
})
