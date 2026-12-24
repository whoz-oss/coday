import { HttpErrorResponse } from '@angular/common/http'
import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { Case, NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { Subject } from 'rxjs'
import { CaseStateService } from '../../services/case-state.service'
import { ContinueCaseDialogComponent } from './continue-case-dialog.component'

const ns = (id: string, name: string, personal = false): NamespaceListItem => ({
  id,
  name,
  role: NamespaceListItemRoleEnum.MEMBER,
  favorite: false,
  personal,
})

const TARGETS = [ns('cur', 'Current'), ns('me', 'My space', true), ns('a', 'Alpha'), ns('b', 'Bravo')]
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/

/** Hosts the dialog the way the shell does: the open state and the lists belong to the host. */
@Component({
  imports: [ContinueCaseDialogComponent],
  template: `<agentos-continue-case-dialog
    [open]="open()"
    [caseId]="caseId()"
    [targets]="targets()"
    [currentNamespaceId]="currentNamespaceId()"
    [sourceProjectName]="sourceProjectName()"
    (continued)="continued.push($event)"
    (cancelled)="cancelled = cancelled + 1"
  />`,
})
class HostComponent {
  readonly open = signal(true)
  readonly caseId = signal<string | null>('source-1')
  readonly targets = signal<NamespaceListItem[]>(TARGETS)
  readonly currentNamespaceId = signal<string | null>('cur')
  readonly sourceProjectName = signal<string | null>(null)
  readonly continued: Case[] = []
  cancelled = 0
}

describe('ContinueCaseDialogComponent', () => {
  let fixture: ComponentFixture<HostComponent>
  let host: HostComponent
  let continueIn: jest.Mock
  let request: Subject<Case>

  const root = () => fixture.nativeElement as HTMLElement
  const dialog = () => root().querySelector<HTMLElement>('[role="dialog"]')
  const select = () => root().querySelector<HTMLSelectElement>('select')!
  const checkbox = () => root().querySelector<HTMLInputElement>('input[type="checkbox"]')!
  async function toggleFiles(): Promise<void> {
    checkbox().click()
    await settle()
  }
  const button = (label: string) =>
    Array.from(root().querySelectorAll<HTMLButtonElement>('button')).find(
      (b) => (b.textContent ?? '').trim() === label
    )!
  const text = () => (root().textContent ?? '').replace(/\s+/g, ' ')

  async function settle(): Promise<void> {
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
  }

  async function pick(id: string): Promise<void> {
    select().value = id
    select().dispatchEvent(new Event('change'))
    await settle()
  }

  beforeEach(async () => {
    request = new Subject<Case>()
    continueIn = jest.fn().mockReturnValue(request)
    TestBed.configureTestingModule({
      imports: [HostComponent],
      providers: [{ provide: CaseStateService, useValue: { continueIn } }],
    })
    fixture = TestBed.createComponent(HostComponent)
    host = fixture.componentInstance
    await settle()
  })

  afterEach(() => TestBed.resetTestingModule())

  it('is a labelled modal dialog described by its lead sentence, and renders nothing while closed', async () => {
    expect(dialog()?.getAttribute('aria-modal')).toBe('true')
    expect(dialog()?.getAttribute('aria-labelledby')).toBeTruthy()
    expect(root().querySelector('h2')?.textContent).toContain('Continue in a new case')
    const lead = root().querySelector<HTMLElement>(`#${dialog()!.getAttribute('aria-describedby')}`)
    expect(lead?.textContent).toContain('Start a fresh conversation that picks up where this one left off.')

    host.open.set(false)
    await settle()

    expect(dialog()).toBeNull()
  })

  it('puts the initial focus on the namespace select', () => {
    expect(document.activeElement).toBe(select())
  })

  it('lists the targets in the order given, with the case namespace selected and flagged, and the personal one flagged', () => {
    const options = Array.from(select().options).map((o) => (o.textContent ?? '').trim())

    expect(options).toEqual(['Current (this namespace)', 'My space (personal)', 'Alpha', 'Bravo'])
    expect(select().value).toBe('cur')
  })

  it('flags a personal case namespace as "this namespace" only', async () => {
    host.currentNamespaceId.set('me')
    await settle()

    const options = Array.from(select().options).map((o) => (o.textContent ?? '').trim())
    expect(options).toContain('My space (this namespace)')
    expect(options.some((o) => o.includes('(personal)'))).toBe(false)
  })

  it('shows the short texts: namespace select, copy of the files and what is carried over', () => {
    expect(text()).toContain('Namespace')
    expect(text()).toContain('Copy the case files')
    expect(text()).toContain('Only the messages are carried over, not the tool calls.')
  })

  it('warns that the admins can see the case only when the chosen namespace is not the one of the case', async () => {
    expect(text()).not.toContain('Admins of')

    await pick('a')
    expect(text()).toContain('Admins of Alpha will be able to see it.')

    await pick('cur')
    expect(text()).not.toContain('Admins of')
  })

  describe('project of the case', () => {
    it('says nothing about a project for a namespace-level case', async () => {
      await pick('a')

      expect(text()).not.toContain('stays in the project')
      expect(text()).not.toContain('will not belong to a project')
    })

    it('says the new case stays in the project when continued in the namespace of the case', async () => {
      host.sourceProjectName.set('Apollo')
      await settle()

      expect(text()).toContain('The new case stays in the project Apollo.')
      expect(text()).not.toContain('will not belong to a project')
    })

    it('says the new case will not belong to a project when continued in another namespace', async () => {
      host.sourceProjectName.set('Apollo')
      await pick('a')

      expect(text()).toContain('It will not belong to a project.')
      expect(text()).not.toContain('stays in the project')

      await pick('cur')
      expect(text()).toContain('The new case stays in the project Apollo.')
    })
  })

  it('continues on the preselected namespace, the one of the case', async () => {
    button('Continue').click()
    await settle()

    expect(continueIn).toHaveBeenCalledWith('source-1', 'cur', expect.stringMatching(UUID), true)
  })

  it('continues once with the case, the chosen namespace and a new uuid, even on a double click', async () => {
    await pick('a')
    const continueButton = button('Continue')

    continueButton.click()
    continueButton.click()
    await settle()

    expect(continueIn).toHaveBeenCalledTimes(1)
    expect(continueIn).toHaveBeenCalledWith('source-1', 'a', expect.stringMatching(UUID), true)
  })

  it('labels the namespace select and draws the files checkbox as a check row', () => {
    const label = root().querySelector<HTMLLabelElement>('label.ds-field__label')!
    expect(label.textContent).toContain('Namespace')
    expect(label.htmlFor).toBe(select().id)
    expect(select().classList).toContain('ds-control')
    expect(checkbox().closest('label')?.classList).toContain('ds-check')
  })

  it('offers to copy the case files, checked, and sends false once it is unchecked', async () => {
    expect(text()).toContain('Copy the case files')
    expect(checkbox().checked).toBe(true)

    await toggleFiles()
    button('Continue').click()
    await settle()

    expect(continueIn).toHaveBeenCalledTimes(1)
    expect(continueIn).toHaveBeenCalledWith('source-1', 'cur', expect.stringMatching(UUID), false)
  })

  it('checks the box again on every opening, even after it was unchecked', async () => {
    await toggleFiles()
    expect(checkbox().checked).toBe(false)

    host.open.set(false)
    await settle()
    host.open.set(true)
    await settle()

    expect(checkbox().checked).toBe(true)
  })

  it('asks for another case id when the files are toggled, and forgets the error', async () => {
    button('Continue').click()
    request.error(new HttpErrorResponse({ status: 422, error: { message: 'The files of this case total 80 MB' } }))
    await settle()
    const first = continueIn.mock.calls[0]![2]
    request = new Subject<Case>()
    continueIn.mockReturnValue(request)

    await toggleFiles()
    expect(root().querySelector('[role="alert"]')).toBeNull()
    button('Continue').click()
    await settle()

    expect(continueIn.mock.calls[1]![3]).toBe(false)
    expect(continueIn.mock.calls[1]![2]).not.toBe(first)
  })

  it('locks the box while the case is being created', async () => {
    button('Continue').click()
    await settle()

    expect(checkbox().disabled).toBe(true)
  })

  it('shows the message of the server as it is when the files are over the limit', async () => {
    button('Continue').click()
    request.error(
      new HttpErrorResponse({
        status: 422,
        error: {
          message: 'The files of this case total 80 MB, above the 50 MB limit. Continue without copying the files.',
        },
      })
    )
    await settle()

    expect(root().querySelector('[role="alert"]')?.textContent).toContain(
      'The files of this case total 80 MB, above the 50 MB limit. Continue without copying the files.'
    )
    expect(dialog()).not.toBeNull()
    expect(button('Continue').disabled).toBe(false)
  })

  it('shows the progress while the case is created, and locks the dialog', async () => {
    button('Continue').click()
    await settle()

    expect(root().querySelector('[role="status"]')?.textContent).toContain('Creating your case in Current...')
    expect(select().disabled).toBe(true)
    expect(button('Continue').disabled).toBe(true)
    expect(button('Cancel').disabled).toBe(true)
  })

  it('does not close on Escape or on the backdrop while the case is being created', async () => {
    button('Continue').click()
    await settle()

    root().querySelector<HTMLElement>('.ds-dialog__backdrop')!.click()
    root()
      .querySelector<HTMLElement>('.ds-dialog__backdrop')!
      .dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await settle()

    expect(host.cancelled).toBe(0)
  })

  it('emits the new case on success, once', async () => {
    button('Continue').click()
    const created = { id: 'new-1', namespaceId: 'me' } as Case

    request.next(created)
    request.complete()
    await settle()

    expect(host.continued).toEqual([created])
  })

  it('shows the error, stays open and enables Continue again when the server fails', async () => {
    button('Continue').click()
    request.error(new HttpErrorResponse({ status: 500, error: { message: 'Namespace not found: x' } }))
    await settle()

    expect(root().querySelector('[role="alert"]')?.textContent).toContain(
      'The case could not be created: Namespace not found: x'
    )
    expect(dialog()).not.toBeNull()
    expect(button('Continue').disabled).toBe(false)
    expect(host.continued).toEqual([])
  })

  it('falls back to a generic message when the error carries none', async () => {
    button('Continue').click()
    request.error(new Error('offline'))
    await settle()

    expect(root().querySelector('[role="alert"]')?.textContent).toContain(
      'The case could not be created: please try again'
    )
  })

  it.each([500, 409, 422])('retries with another case id after the server answered %s', async (status) => {
    button('Continue').click()
    request.error(new HttpErrorResponse({ status }))
    await settle()
    request = new Subject<Case>()
    continueIn.mockReturnValue(request)

    button('Continue').click()
    await settle()

    expect(continueIn).toHaveBeenCalledTimes(2)
    expect(continueIn.mock.calls[1]![2]).not.toBe(continueIn.mock.calls[0]![2])
  })

  it('retries with the same case id when the server never answered (status 0), so no second case is created', async () => {
    button('Continue').click()
    request.error(new HttpErrorResponse({ status: 0 }))
    await settle()
    request = new Subject<Case>()
    continueIn.mockReturnValue(request)

    button('Continue').click()
    await settle()

    expect(continueIn).toHaveBeenCalledTimes(2)
    expect(continueIn.mock.calls[1]![2]).toBe(continueIn.mock.calls[0]![2])
  })

  it('asks for another case id when the namespace changes, and forgets the error', async () => {
    button('Continue').click()
    request.error(new HttpErrorResponse({ status: 500 }))
    await settle()
    const first = continueIn.mock.calls[0]![2]
    request = new Subject<Case>()
    continueIn.mockReturnValue(request)

    await pick('b')
    expect(root().querySelector('[role="alert"]')).toBeNull()
    button('Continue').click()
    await settle()

    expect(continueIn.mock.calls[1]![1]).toBe('b')
    expect(continueIn.mock.calls[1]![2]).not.toBe(first)
  })

  it('starts clean when it is opened again: first namespace, a new case id, no error', async () => {
    await pick('b')
    button('Continue').click()
    request.error(new HttpErrorResponse({ status: 500 }))
    await settle()
    const first = continueIn.mock.calls[0]![2]

    host.open.set(false)
    await settle()
    host.open.set(true)
    await settle()
    request = new Subject<Case>()
    continueIn.mockReturnValue(request)

    expect(select().value).toBe('cur')
    expect(root().querySelector('[role="alert"]')).toBeNull()
    button('Continue').click()
    await settle()
    expect(continueIn.mock.calls[1]![2]).not.toBe(first)
  })

  it('emits cancelled from the Cancel button, Escape and the backdrop', async () => {
    button('Cancel').click()
    root()
      .querySelector<HTMLElement>('.ds-dialog__backdrop')!
      .dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    root().querySelector<HTMLElement>('.ds-dialog__backdrop')!.click()

    expect(host.cancelled).toBe(3)
  })

  it('does not cancel on a click inside the dialog', () => {
    dialog()!.click()

    expect(host.cancelled).toBe(0)
  })

  it('says no namespace is available, and cannot continue, when the list is empty', async () => {
    host.targets.set([])
    await settle()

    expect(text()).toContain('No namespace is available.')
    expect(root().querySelector('select')).toBeNull()
    expect(button('Continue').disabled).toBe(true)
    button('Continue').click()
    expect(continueIn).not.toHaveBeenCalled()
  })

  it('does nothing without a case to continue', async () => {
    host.caseId.set(null)
    await settle()

    button('Continue').click()

    expect(continueIn).not.toHaveBeenCalled()
  })
})
