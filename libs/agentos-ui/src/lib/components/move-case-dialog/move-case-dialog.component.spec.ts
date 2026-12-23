import { HttpErrorResponse } from '@angular/common/http'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ProjectApiService } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { MoveCaseDialogComponent, moveDestinations, moveErrorMessage } from './move-case-dialog.component'

describe('moveDestinations', () => {
  const projects = [
    { id: 'p1', name: 'Alpha', accessible: true },
    { id: 'p2', name: 'Secret', accessible: false },
    { id: 'p3', name: 'Beta', accessible: true },
  ]

  it('lists the namespace level first, then the projects the caller can open, never a locked one', () => {
    expect(moveDestinations(projects, null).map((option) => option.label)).toEqual(['Namespace level', 'Alpha', 'Beta'])
  })

  it('never offers an archived project as a destination', () => {
    const withArchived = [...projects, { id: 'p4', name: 'Old', accessible: true, archived: true }]

    expect(moveDestinations(withArchived, null).map((option) => option.label)).toEqual([
      'Namespace level',
      'Alpha',
      'Beta',
    ])
  })

  it('still names the archived project a case is in, as its current place, so the dialog says where it is', () => {
    const withArchived = [...projects, { id: 'p4', name: 'Old', accessible: true, archived: true }]
    const options = moveDestinations(withArchived, 'p4')

    expect(options.map((option) => option.label)).toEqual(['Namespace level', 'Alpha', 'Beta', 'Old'])
    expect(options.find((option) => option.id === 'p4')?.current).toBe(true)
  })

  it('marks the current place, whichever it is', () => {
    expect(
      moveDestinations(projects, null)
        .filter((option) => option.current)
        .map((o) => o.label)
    ).toEqual(['Namespace level'])
    expect(
      moveDestinations(projects, 'p3')
        .filter((option) => option.current)
        .map((o) => o.label)
    ).toEqual(['Beta'])
  })
})

describe('moveErrorMessage', () => {
  const http = (status: number, message?: string) =>
    new HttpErrorResponse({ status, error: message ? { message } : null })

  it('says why the move was refused', () => {
    expect(moveErrorMessage(http(403))).toBe('Only an admin of the namespace can move a case.')
    expect(moveErrorMessage(http(404))).toBe('This case or project no longer exists.')
    expect(moveErrorMessage(http(409))).toBe('This case is running. Stop it, then move it.')
    expect(moveErrorMessage(http(400, 'Move its root case'))).toBe('Move its root case')
    expect(moveErrorMessage(http(400))).toBe('This case cannot be moved there.')
    expect(moveErrorMessage(http(500))).toBe('The case could not be moved. Please try again.')
    expect(moveErrorMessage(new Error('x'))).toBe('The case could not be moved. Please try again.')
  })
})

describe('MoveCaseDialogComponent', () => {
  const preview = (over: Record<string, unknown> = {}) => ({
    sourceProjectId: null,
    targetProjectId: 'p1',
    warnings: [],
    losingAccess: [],
    keptAsCaseGuests: [],
    ...over,
  })
  const projects = [
    { id: 'p1', namespaceId: 'ns', name: 'Alpha', accessible: true },
    { id: 'p2', namespaceId: 'ns', name: 'Beta', accessible: true },
  ]

  let api: { previewCaseMove: jest.Mock; moveCase: jest.Mock }
  let fixture: ComponentFixture<MoveCaseDialogComponent>
  let moved: unknown[]
  let cancelled: number

  function render(currentProjectId: string | null = null): void {
    api = {
      previewCaseMove: jest.fn().mockReturnValue(of(preview())),
      moveCase: jest.fn().mockReturnValue(of({ id: 'c-1', projectId: 'p1' })),
    }
    TestBed.configureTestingModule({
      imports: [MoveCaseDialogComponent],
      providers: [{ provide: ProjectApiService, useValue: api }],
    })
    fixture = TestBed.createComponent(MoveCaseDialogComponent)
    moved = []
    cancelled = 0
    fixture.componentInstance.moved.subscribe((value) => moved.push(value))
    fixture.componentInstance.cancelled.subscribe(() => cancelled++)
    fixture.componentRef.setInput('caseId', 'c-1')
    fixture.componentRef.setInput('caseTitle', 'My case')
    fixture.componentRef.setInput('currentProjectId', currentProjectId)
    fixture.componentRef.setInput('projects', projects)
    fixture.componentRef.setInput('open', true)
    fixture.detectChanges()
  }

  const host = () => fixture.nativeElement as HTMLElement
  const radios = () => Array.from(host().querySelectorAll<HTMLInputElement>('input[type="radio"]'))
  const choose = (index: number) => {
    radios()[index].dispatchEvent(new Event('change'))
    fixture.detectChanges()
  }
  const moveButton = () => host().querySelector('.move-case-dialog__button--confirm') as HTMLButtonElement

  afterEach(() => TestBed.resetTestingModule())

  it('names the case and offers the namespace level and every project', () => {
    render()

    expect(host().querySelector('.ds-dialog__title')?.textContent).toContain('My case')
    expect(Array.from(host().querySelectorAll('.move-case-dialog__option')).map((o) => o.textContent?.trim())).toEqual([
      expect.stringContaining('Namespace level'),
      'Alpha',
      'Beta',
    ])
  })

  it('disables the place the case is in already, and says so', () => {
    render('p1')

    expect(radios().map((radio) => radio.disabled)).toEqual([false, true, false])
    expect(host().textContent).toContain('current place')
  })

  it('cannot move before a place is chosen and its preview shown', () => {
    render()

    expect(moveButton().disabled).toBe(true)
    expect(api.moveCase).not.toHaveBeenCalled()
  })

  it('previews a choice, changing nothing, then enables Move', () => {
    render()

    choose(1)

    expect(api.previewCaseMove).toHaveBeenCalledWith('c-1', { targetProjectId: 'p1' })
    expect(api.moveCase).not.toHaveBeenCalled()
    expect(moveButton().disabled).toBe(false)
  })

  it('previews the namespace level with a null project', () => {
    render('p1')

    choose(0)

    expect(api.previewCaseMove).toHaveBeenCalledWith('c-1', { targetProjectId: null })
  })

  it('shows the warnings, who loses access and who stays as a case guest', () => {
    render('p1')
    api.previewCaseMove.mockReturnValue(
      of(
        preview({
          warnings: ['This case leaves the project "Alpha".'],
          losingAccess: [{ id: 'u1', firstname: 'Ada', lastname: 'Lovelace' }],
          keptAsCaseGuests: [{ id: 'u2', email: 'g@x.io' }],
        })
      )
    )

    choose(0)

    expect(host().textContent).toContain('This case leaves the project "Alpha".')
    expect(host().textContent).toContain('These people will lose access to the case')
    expect(host().textContent).toContain('Ada Lovelace')
    expect(host().textContent).toContain('stay on the case as case guests')
    expect(host().textContent).toContain('g@x.io')
  })

  it('says nobody loses anything when the preview is empty', () => {
    render()

    choose(1)

    expect(host().textContent).toContain('Nobody loses access')
  })

  it('moves to the chosen place and gives the moved case back', () => {
    render()
    choose(1)

    moveButton().click()

    expect(api.moveCase).toHaveBeenCalledWith('c-1', { targetProjectId: 'p1' })
    expect(moved).toEqual([{ id: 'c-1', projectId: 'p1' }])
  })

  it('says a running case cannot be moved, and stays open', () => {
    render()
    choose(1)
    api.moveCase.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 409 })))

    moveButton().click()
    fixture.detectChanges()

    expect(host().querySelector('[role="alert"]')?.textContent).toContain('This case is running')
    expect(moved).toEqual([])
    expect(moveButton().disabled).toBe(false)
  })

  it('shows the refusal of the preview and keeps Move disabled', () => {
    render()
    api.previewCaseMove.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 403 })))

    choose(1)

    expect(host().querySelector('[role="alert"]')?.textContent).toContain('Only an admin of the namespace')
    expect(moveButton().disabled).toBe(true)
  })

  it('applies only the answer to the latest choice', () => {
    render()
    const first = new Subject<unknown>()
    api.previewCaseMove.mockReturnValueOnce(first)
    choose(1)
    api.previewCaseMove.mockReturnValueOnce(of(preview({ warnings: ['second'] })))
    choose(2)

    first.next(preview({ warnings: ['first'] }))
    fixture.detectChanges()

    expect(host().textContent).toContain('second')
    expect(host().textContent).not.toContain('first')
  })

  it('sends one move while the first is pending, and cannot be cancelled meanwhile', () => {
    render()
    choose(1)
    api.moveCase.mockReturnValue(new Subject())

    moveButton().click()
    moveButton().click()
    ;(host().querySelector('.ds-dialog__backdrop') as HTMLElement).click()

    expect(api.moveCase).toHaveBeenCalledTimes(1)
    expect(cancelled).toBe(0)
  })

  it('cancels from the button and from the backdrop', () => {
    render()
    ;(host().querySelector('.move-case-dialog__button--cancel') as HTMLButtonElement).click()
    ;(host().querySelector('.ds-dialog__backdrop') as HTMLElement).click()

    expect(cancelled).toBe(2)
  })

  describe('focus', () => {
    const settle = async () => {
      fixture.detectChanges()
      await fixture.whenStable()
      fixture.detectChanges()
    }
    const pressShiftTab = (target: HTMLElement) =>
      target.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Tab', shiftKey: true, bubbles: true, cancelable: true })
      )

    it('starts on the first enabled radio: the current place is disabled', async () => {
      render()
      await settle()

      expect(radios()[0].disabled).toBe(true)
      expect(document.activeElement).toBe(radios()[1])
    })

    it('stays in the dialog on Shift+Tab from the chosen radio, on the last enabled action', async () => {
      render()
      await settle()
      choose(1)
      radios()[1].focus()

      pressShiftTab(radios()[1])

      expect(host().querySelector('.ds-dialog__panel')?.contains(document.activeElement)).toBe(true)
      expect(document.activeElement).toBe(moveButton())
    })
  })

  it('starts clean at each opening', () => {
    render()
    choose(1)

    fixture.componentRef.setInput('open', false)
    fixture.detectChanges()
    fixture.componentRef.setInput('open', true)
    fixture.detectChanges()

    expect(moveButton().disabled).toBe(true)
    expect(radios().some((radio) => radio.checked)).toBe(false)
  })
})
