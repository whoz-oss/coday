import { HttpErrorResponse } from '@angular/common/http'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { of, Subject, throwError } from 'rxjs'
import { ProjectStateService } from '../../services/project-state.service'
import {
  NewProjectDialogComponent,
  PROJECT_DESCRIPTION_MAX,
  PROJECT_NAME_MAX,
  projectCreateErrorMessage,
  validateProjectFields,
} from './new-project-dialog.component'

describe('validateProjectFields', () => {
  it('needs a name', () => {
    expect(validateProjectFields('   ', '')).toBe('Enter a name for the project.')
    expect(validateProjectFields('Alpha', '')).toBeNull()
  })

  it('bounds the name on its trimmed length, and the description', () => {
    expect(validateProjectFields('a'.repeat(PROJECT_NAME_MAX), '')).toBeNull()
    expect(validateProjectFields(` ${'a'.repeat(PROJECT_NAME_MAX)} `, '')).toBeNull()
    expect(validateProjectFields('a'.repeat(PROJECT_NAME_MAX + 1), '')).toContain('limited to 100')
    expect(validateProjectFields('A', 'd'.repeat(PROJECT_DESCRIPTION_MAX + 1))).toContain('limited to 1000')
  })
})

describe('projectCreateErrorMessage', () => {
  const http = (status: number, message?: string) =>
    new HttpErrorResponse({ status, error: message ? { message } : null })

  it('names the cause the creator can act on', () => {
    expect(projectCreateErrorMessage(http(409))).toBe('This project name is not available in this namespace.')
    expect(projectCreateErrorMessage(http(400, 'Name too long'))).toBe('Name too long')
    expect(projectCreateErrorMessage(http(400))).toBe('This name or description is not valid.')
    expect(projectCreateErrorMessage(http(403))).toBe('You cannot create a project in this namespace.')
    expect(projectCreateErrorMessage(http(500))).toBe('The project could not be created. Please try again.')
    expect(projectCreateErrorMessage(new Error('x'))).toBe('The project could not be created. Please try again.')
  })
})

describe('NewProjectDialogComponent', () => {
  let create: jest.Mock
  let fixture: ComponentFixture<NewProjectDialogComponent>
  let created: unknown[]
  let cancelled: number

  function render(open = true): void {
    create = jest.fn().mockReturnValue(of({ id: 'p-new', namespaceId: 'ns-1', name: 'Alpha' }))
    TestBed.configureTestingModule({
      imports: [NewProjectDialogComponent],
      providers: [{ provide: ProjectStateService, useValue: { create } }],
    })
    fixture = TestBed.createComponent(NewProjectDialogComponent)
    created = []
    cancelled = 0
    fixture.componentInstance.created.subscribe((project) => created.push(project))
    fixture.componentInstance.cancelled.subscribe(() => cancelled++)
    fixture.componentRef.setInput('namespaceId', 'ns-1')
    fixture.componentRef.setInput('open', open)
    fixture.detectChanges()
  }

  const host = () => fixture.nativeElement as HTMLElement
  const type = (selector: string, value: string) => {
    const el = host().querySelector(selector) as HTMLInputElement | HTMLTextAreaElement
    el.value = value
    el.dispatchEvent(new Event('input'))
    fixture.detectChanges()
  }
  const submit = () => {
    ;(host().querySelector('form') as HTMLFormElement).dispatchEvent(new Event('submit'))
    fixture.detectChanges()
  }

  afterEach(() => TestBed.resetTestingModule())

  it('renders nothing while closed', () => {
    render(false)

    expect(host().querySelector('form')).toBeNull()
  })

  it('puts the initial focus on the name input', async () => {
    render()
    fixture.detectChanges()
    await fixture.whenStable()

    expect(document.activeElement).toBe(host().querySelector('input[type="text"]'))
  })

  it('keeps Create disabled until a name is typed', () => {
    render()
    const button = () => host().querySelector('button[type="submit"]') as HTMLButtonElement
    expect(button().disabled).toBe(true)

    type('input[type="text"]', 'Alpha')

    expect(button().disabled).toBe(false)
  })

  it('creates the project with the trimmed name and description, then says so', () => {
    render()
    type('input[type="text"]', '  Alpha  ')
    type('textarea', ' the first one ')

    submit()

    expect(create).toHaveBeenCalledWith('ns-1', 'Alpha', 'the first one', 'PUBLIC')
    expect(created).toHaveLength(1)
  })

  const visibilitySwitch = () => host().querySelector('#new-project-visibility') as HTMLInputElement

  it('is public by default: the Private toggle is off and PUBLIC is sent', () => {
    render()
    type('input[type="text"]', 'Alpha')

    expect(visibilitySwitch().getAttribute('role')).toBe('switch')
    expect(visibilitySwitch().checked).toBe(false)
    submit()

    expect(create.mock.calls[0][3]).toBe('PUBLIC')
  })

  it('sends PRIVATE when the Private toggle is switched on', () => {
    render()
    type('input[type="text"]', 'Secret')
    visibilitySwitch().click()
    fixture.detectChanges()

    submit()

    expect(create).toHaveBeenCalledWith('ns-1', 'Secret', '', 'PRIVATE')
  })

  it('renders a toggle, with no radio button and no select, for the visibility', () => {
    render()

    expect(host().querySelector('input[type="radio"]')).toBeNull()
    expect(host().querySelector('select')).toBeNull()
  })

  it('names the namespace in the visibility hint', () => {
    render()
    fixture.componentRef.setInput('namespaceName', 'Acme')
    fixture.detectChanges()

    expect(host().querySelector('#new-project-visibility-hint')?.textContent).toContain('Acme')
  })

  it('goes back to public at each opening', () => {
    render()
    visibilitySwitch().click()
    fixture.detectChanges()

    fixture.componentRef.setInput('open', false)
    fixture.detectChanges()
    fixture.componentRef.setInput('open', true)
    fixture.detectChanges()

    expect(visibilitySwitch().checked).toBe(false)
  })

  it('shows a name already used inline, and stays open', () => {
    render()
    create.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 409 })))
    type('input[type="text"]', 'Alpha')

    submit()

    expect(host().querySelector('[role="alert"]')?.textContent).toContain('not available')
    expect(created).toEqual([])
    expect(host().querySelector('form')).not.toBeNull()
  })

  it('clears the error as soon as the name is edited', () => {
    render()
    create.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 409 })))
    type('input[type="text"]', 'Alpha')
    submit()

    type('input[type="text"]', 'Alpha 2')

    expect(host().querySelector('[role="alert"]')).toBeNull()
  })

  it('sends one request while the first is pending', () => {
    render()
    const pending = new Subject<unknown>()
    create.mockReturnValue(pending)
    type('input[type="text"]', 'Alpha')

    submit()
    submit()

    expect(create).toHaveBeenCalledTimes(1)
  })

  it('cancels from the button, and from the backdrop, but not while creating', () => {
    render()
    ;(host().querySelector('.new-project-dialog__button--cancel') as HTMLButtonElement).click()
    expect(cancelled).toBe(1)
    ;(host().querySelector('.ds-dialog__backdrop') as HTMLElement).click()
    expect(cancelled).toBe(2)

    create.mockReturnValue(new Subject())
    type('input[type="text"]', 'Alpha')
    submit()
    ;(host().querySelector('.ds-dialog__backdrop') as HTMLElement).click()
    expect(cancelled).toBe(2)
  })

  it('starts clean at each opening', () => {
    render()
    type('input[type="text"]', 'Alpha')

    fixture.componentRef.setInput('open', false)
    fixture.detectChanges()
    fixture.componentRef.setInput('open', true)
    fixture.detectChanges()

    expect((host().querySelector('input[type="text"]') as HTMLInputElement).value).toBe('')
  })
})
