import { HttpErrorResponse } from '@angular/common/http'
import { TestBed } from '@angular/core/testing'
import {
  ConfigFile,
  ConfigFileDiff,
  ConfigFileKindEnum,
  ConfigFileStateEnum,
  ConfigFileWriteResult,
  MemberItemRoleEnum,
} from '@whoz-oss/agentos-api-client'
import { ActivatedRoute } from '@angular/router'
import { of, throwError } from 'rxjs'
import { ConfigFilesService } from '../../services/config-files.service'
import { hasAtLeastRole } from '../namespace-settings-layout/namespace-settings-access'
import { NamespaceRole, NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { ConfigFilePanelComponent } from './config-file-panel.component'

describe('ConfigFilePanelComponent', () => {
  const entry = (state: ConfigFileStateEnum, modified?: boolean): ConfigFile => ({
    kind: ConfigFileKindEnum.AGENT,
    name: 'coday',
    path: 'agents/coday.yaml',
    configId: 'copy',
    state,
    modified,
  })
  const diff = (overrides: Partial<ConfigFileDiff> = {}): ConfigFileDiff => ({
    kind: ConfigFileKindEnum.AGENT,
    name: 'coday',
    configId: 'copy',
    path: 'agents/coday.yaml',
    modified: true,
    files: [
      {
        path: 'agents/coday.yaml',
        fileContent: 'name: coday\nintegrations:\n  JIRA: null\n',
        configContent: 'name: coday\ninstructions: Answer in French.\n',
      },
    ],
    editByHand: false,
    notes: [],
    hash: 'hash',
    unread: [],
    fileOnly: [],
    lostOnWrite: [],
    alsoReadBy: [],
    cannotWrite: [],
    cannotDiscard: [],
    ...overrides,
  })
  const deleted: ConfigFileWriteResult = { path: 'agents/coday.yaml', written: true, copyDeleted: true }

  async function render(
    file: ConfigFile,
    service: Partial<Record<keyof ConfigFilesService, jest.Mock>> = {},
    extra = {},
    role: NamespaceRole = MemberItemRoleEnum.ADMIN
  ) {
    await TestBed.configureTestingModule({
      imports: [ConfigFilePanelComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { snapshot: { params: { namespaceId: 'ns-1' } } } },
        {
          provide: NamespaceRoleStateService,
          useValue: { isAdminOfNamespace$: () => of(hasAtLeastRole(role, MemberItemRoleEnum.ADMIN)) },
        },
        {
          provide: ConfigFilesService,
          useValue: {
            diff: jest.fn().mockReturnValue(of(diff())),
            writeToFile: jest.fn(),
            discard: jest.fn(),
            ...service,
          },
        },
      ],
    }).compileComponents()
    const fixture = TestBed.createComponent(ConfigFilePanelComponent)
    fixture.componentRef.setInput('file', file)
    fixture.componentRef.setInput('noun', 'agent config')
    Object.entries(extra).forEach(([name, value]) => fixture.componentRef.setInput(name, value))
    const settled = jest.fn()
    fixture.componentInstance.settled.subscribe(settled)
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
    const element = fixture.nativeElement as HTMLElement
    const button = (label: string) =>
      Array.from(element.querySelectorAll('button')).find(
        (node) => node.textContent?.trim() === label
      ) as HTMLButtonElement
    return { fixture, element, settled, button }
  }

  it('warns, on a config read from its file, that saving it creates a copy that masks the file', async () => {
    const { element } = await render(entry(ConfigFileStateEnum.FILE), {}, { savingCreatesCopy: true })

    expect(element.textContent).toContain('This agent config is read from agents/coday.yaml.')
    expect(element.querySelector('ds-card')).toBeNull()
  })

  it('shows how an out of sync copy differs from its file, lines of the file in − and of the copy in +', async () => {
    const { element, button } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, true))

    expect(element.textContent).toContain('AgentOS uses this database copy and ignores agents/coday.yaml.')
    const rows = Array.from(element.querySelectorAll('.config-file-panel__row')).map((row) => row.textContent)
    expect(rows).toContain('− integrations:')
    expect(rows).toContain('+ instructions: Answer in French.')
    expect(button('Write to file').disabled).toBe(false)
    expect(button('Discard changes')).toBeTruthy()
    // The form already ends with Export as YAML.
    expect(button('Download file')).toBeUndefined()
  })

  it('writes the copy to its file once confirmed, with the hash of the file it showed', async () => {
    const writeToFile = jest.fn().mockReturnValue(of(deleted))
    const { fixture, element, settled, button } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, true), {
      writeToFile,
    })

    button('Write to file').click()
    fixture.detectChanges()
    expect(element.querySelector('[role="dialog"]')?.textContent).toContain(
      'Write this agent config to agents/coday.yaml?'
    )
    ;(element.querySelector('.ds-confirm-dialog__button--confirm') as HTMLButtonElement).click()

    expect(writeToFile).toHaveBeenCalledWith(ConfigFileKindEnum.AGENT, 'copy', 'hash')
    expect(settled).toHaveBeenCalled()
  })

  it('says why a write failed and points to the export of the form', async () => {
    const writeToFile = jest.fn().mockReturnValue(
      throwError(
        () =>
          new HttpErrorResponse({
            status: 422,
            error: { message: "AgentOS is not allowed to write in agents of this namespace's config folder." },
          })
      )
    )
    const { fixture, element, settled, button } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, true), {
      writeToFile,
    })

    button('Write to file').click()
    fixture.detectChanges()
    ;(element.querySelector('.ds-confirm-dialog__button--confirm') as HTMLButtonElement).click()
    fixture.detectChanges()

    expect(element.textContent).toContain(
      "AgentOS is not allowed to write in agents of this namespace's config folder."
    )
    expect(element.textContent).toContain('You can export it as YAML at the bottom of this form')
    expect(settled).not.toHaveBeenCalled()
  })

  it('disables the write, and says why, when the copy holds what a file cannot', async () => {
    const reason = 'The parameter token holds a credential in clear.'
    const { element, button } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, true), {
      diff: jest.fn().mockReturnValue(of(diff({ cannotWrite: [reason] }))),
    })

    expect(element.textContent).toContain(reason)
    expect(button('Write to file').disabled).toBe(true)
    expect(button('Discard changes').disabled).toBe(false)
  })

  it('offers only to use the file again when the copy says the same', async () => {
    const discard = jest.fn().mockReturnValue(of({ ...deleted, written: false }))
    const { fixture, element, settled, button } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, false), {
      diff: jest.fn().mockReturnValue(of(diff({ modified: false, files: [] }))),
      discard,
    })

    expect(element.textContent).toContain('This copy says the same as the file.')
    expect(button('Write to file')).toBeUndefined()
    button('Use the file again').click()
    fixture.detectChanges()
    ;(element.querySelector('.ds-confirm-dialog__button--confirm') as HTMLButtonElement).click()

    expect(discard).toHaveBeenCalledWith(ConfigFileKindEnum.AGENT, 'copy')
    expect(settled).toHaveBeenCalled()
  })

  it('discards the changes once confirmed', async () => {
    const discard = jest.fn().mockReturnValue(of({ ...deleted, written: false }))
    const { fixture, element, settled, button } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, true), { discard })

    button('Discard changes').click()
    fixture.detectChanges()
    expect(element.querySelector('[role="dialog"]')?.textContent).toContain('Discard the changes?')
    ;(element.querySelector('.ds-confirm-dialog__button--confirm') as HTMLButtonElement).click()

    expect(discard).toHaveBeenCalledWith(ConfigFileKindEnum.AGENT, 'copy')
    expect(settled).toHaveBeenCalled()
  })

  it('lists what Write to file leaves in the file, and says in its confirmation what it removes', async () => {
    const { fixture, element, button } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, true), {
      diff: jest
        .fn()
        .mockReturnValue(
          of(diff({ unread: ['aiProvider', 'mandatoryDocs'], fileOnly: ['docs'], lostOnWrite: ['parameters[0].hint'] }))
        ),
    })

    const section = element.querySelector('.config-file-panel__ignored') as HTMLElement
    expect(section.textContent).toContain('Ignored by Write to file')
    const rows = Array.from(section.querySelectorAll('dd')).map((dd, index) => [
      section.querySelectorAll('dt')[index].textContent?.trim(),
      dd.querySelector('.ds-mono')?.textContent?.trim(),
      dd.querySelector('.config-file-panel__reason')?.textContent?.trim(),
    ])
    expect(rows).toEqual([
      ['Kept in the file', 'aiProvider, mandatoryDocs', 'AgentOS does not read them: another tool may.'],
      ['Kept in the file', 'docs', 'Only a file holds them: this database copy runs without them.'],
      [
        'Removed from the file',
        'parameters[0].hint',
        'AgentOS does not read them, and they sit inside a field this copy changes.',
      ],
    ])
    button('Write to file').click()
    fixture.detectChanges()
    const dialog = element.querySelector('[role="dialog"]')?.textContent
    expect(dialog).toContain('Only the fields this copy changes are written')
    expect(dialog).toContain('It removes parameters[0].hint')
  })

  it('says what only the file holds even when the copy says the same as the file', async () => {
    const { element } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, false), {
      diff: jest.fn().mockReturnValue(of(diff({ modified: false, files: [], fileOnly: ['docs'] }))),
    })

    expect(element.textContent).toContain('This copy says the same as the file.')
    expect(element.textContent).toContain('this database copy runs without them')
  })

  it('shows a file AgentOS cannot edit field by field as the copy, with what to keep by hand', async () => {
    const reason = 'The file uses anchors, which AgentOS cannot edit field by field: edit it by hand.'
    const { element, button } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, true), {
      diff: jest
        .fn()
        .mockReturnValue(
          of(diff({ editByHand: true, cannotWrite: [reason], unread: ['mandatoryDocs'], fileOnly: ['docs'] }))
        ),
    })

    expect(element.textContent).toContain('What this copy changes')
    expect(element.textContent).not.toContain('What Write to file changes')
    expect(element.textContent).toContain('lines marked + are this copy in the file format, for you to carry')
    expect(element.textContent).not.toContain('Write to file only changes the fields this copy changes')
    const section = element.querySelector('.config-file-panel__ignored') as HTMLElement
    expect(section.textContent).toContain('Not in this copy')
    expect(section.textContent).not.toContain('Kept in the file')
    const rows = Array.from(section.querySelectorAll('dt')).map((dt) => dt.textContent?.trim())
    expect(rows).toEqual(['Not read by AgentOS', 'Only in a file'])
    expect(section.textContent).toContain('Keep them when you edit the file: this database copy runs without them.')
    expect(element.textContent).toContain(reason)
    expect(button('Write to file').disabled).toBe(true)
  })

  it('shows no ignored section when the write takes everything from the copy', async () => {
    const { element } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, true))

    expect(element.querySelector('.config-file-panel__ignored')).toBeNull()
  })

  describe('by role', () => {
    // A super-admin is an ADMIN of every namespace for the role state.
    it('offers Write to file, and Discard, to an Admin or a Super Admin', async () => {
      const { button } = await render(entry(ConfigFileStateEnum.OVERRIDDEN, true), {}, {}, MemberItemRoleEnum.ADMIN)

      expect(button('Write to file')).toBeDefined()
      expect(button('Discard changes')).toBeDefined()
    })

    it.each([MemberItemRoleEnum.MAINTAINER, MemberItemRoleEnum.MEMBER, null])(
      'hides Write to file, and why it is blocked, from a %s but keeps the diff and Discard',
      async (role) => {
        const reason = 'The parameter token holds a credential in clear.'
        const { element, button } = await render(
          entry(ConfigFileStateEnum.OVERRIDDEN, true),
          { diff: jest.fn().mockReturnValue(of(diff({ cannotWrite: [reason] }))) },
          {},
          role
        )

        expect(button('Write to file')).toBeUndefined()
        expect(element.textContent).not.toContain(reason)
        expect(element.querySelectorAll('.config-file-panel__row').length).toBeGreaterThan(0)
        expect(button('Discard changes')).toBeDefined()
      }
    )
  })
})
