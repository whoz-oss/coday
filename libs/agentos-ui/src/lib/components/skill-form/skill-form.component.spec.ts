import { Directive, input } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router, RouterLink } from '@angular/router'
import { Skill } from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { SkillStateService } from '../../services/skill-state.service'
import { downloadTextFile } from '../../utils/download-text-file'
import { SkillFormComponent } from './skill-form.component'

jest.mock('../../utils/download-text-file', () => ({ downloadTextFile: jest.fn() }))

/** Stands in for RouterLink: these specs do not navigate, and the real one needs a full router. */
// eslint-disable-next-line @angular-eslint/directive-selector -- must match the selector of the directive it replaces
@Directive({ selector: 'a[routerLink]' })
class RouterLinkStubDirective {
  readonly routerLink = input<unknown>()
}

describe('SkillFormComponent', () => {
  let skillState: { getById: jest.Mock; exportAsYaml: jest.Mock; create: jest.Mock; update: jest.Mock }
  let router: { navigate: jest.Mock }
  let fixture: ComponentFixture<SkillFormComponent>

  const skill = {
    id: 'skill-1',
    name: 'deploy',
    description: 'Deploy checklist',
    body: '# Deploy',
    resources: {},
    readOnly: false,
  } as Skill

  function render(skillId: string | null = null, loaded: Skill = skill): HTMLElement {
    skillState = {
      getById: jest.fn().mockReturnValue(of(loaded)),
      exportAsYaml: jest.fn().mockReturnValue(of('name: deploy\n')),
      create: jest.fn().mockReturnValue(of({})),
      update: jest.fn().mockReturnValue(of({})),
    }
    router = { navigate: jest.fn() }
    TestBed.configureTestingModule({
      imports: [SkillFormComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              params: { namespaceId: 'ns-1' },
              paramMap: { get: (key: string) => (key === 'skillId' ? skillId : null) },
            },
          },
        },
        { provide: Router, useValue: router },
        { provide: SkillStateService, useValue: skillState },
      ],
    })
    TestBed.overrideComponent(SkillFormComponent, {
      remove: { imports: [RouterLink] },
      add: { imports: [RouterLinkStubDirective] },
    })
    fixture = TestBed.createComponent(SkillFormComponent)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  const exportButton = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('button')).find((button) => /Export/.test(button.textContent ?? ''))
  const notices = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('ds-notice')).map((notice) => notice.textContent?.trim())

  beforeEach(() => jest.mocked(downloadTextFile).mockClear())

  it('labels the name field "Skill name"', () => {
    const root = render()

    const label = root.querySelector('label[for="skill-name"]')
    expect(label?.textContent?.trim()).toBe('Skill name')
    expect(root.querySelector('input#skill-name')).not.toBeNull()
  })

  describe('create mode', () => {
    it('does not offer the YAML export, there is nothing to export yet', () => {
      const root = render()

      expect(exportButton(root)).toBeUndefined()
      expect(skillState.getById).not.toHaveBeenCalled()
    })
  })

  describe('edit mode', () => {
    it('loads the skill and offers the YAML export next to the save button', () => {
      const root = render('skill-1')

      expect(skillState.getById).toHaveBeenCalledWith('skill-1')
      expect(exportButton(root)?.textContent?.trim()).toBe('Export as YAML')
      expect(exportButton(root)?.getAttribute('type')).toBe('button')
    })

    it('exports the skill by id and downloads it as <name>.yaml', () => {
      const root = render('skill-1')

      exportButton(root)!.click()
      fixture.detectChanges()

      expect(skillState.exportAsYaml).toHaveBeenCalledWith('skill-1')
      expect(downloadTextFile).toHaveBeenCalledWith('name: deploy\n', 'deploy.yaml')
      expect(notices(root)).toEqual([])
    })

    it('shows the failure and keeps the button usable when the export fails', () => {
      const root = render('skill-1')
      skillState.exportAsYaml.mockReturnValue(throwError(() => ({ status: 500 })))

      exportButton(root)!.click()
      fixture.detectChanges()

      expect(notices(root)).toEqual(['Exporting the skill as YAML failed. Try again.'])
      expect(downloadTextFile).not.toHaveBeenCalled()
      expect(exportButton(root)!.disabled).toBe(false)
    })

    it('clears the failure when the export is retried', () => {
      const root = render('skill-1')
      skillState.exportAsYaml.mockReturnValueOnce(throwError(() => ({ status: 500 })))
      exportButton(root)!.click()
      fixture.detectChanges()
      expect(notices(root)).toHaveLength(1)

      exportButton(root)!.click()
      fixture.detectChanges()

      expect(notices(root)).toEqual([])
      expect(downloadTextFile).toHaveBeenCalledWith('name: deploy\n', 'deploy.yaml')
    })

    it('redirects a filesystem-backed skill to its read-only view instead of showing the export', () => {
      const root = render('skill-1', { ...skill, readOnly: true })

      expect(router.navigate).toHaveBeenCalledWith(['/agentos', 'ns-1', 'skills', 'skill-1', 'inspect'])
      expect(exportButton(root)).toBeUndefined()
    })
  })
})
