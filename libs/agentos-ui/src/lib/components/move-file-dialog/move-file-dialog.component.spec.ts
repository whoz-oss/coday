import { HttpErrorResponse } from '@angular/common/http'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ProjectApiService } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import {
  FilePlace,
  FileToMove,
  MoveFileDialogComponent,
  fileMoveErrorMessage,
  fileMoveRequest,
  filePlaces,
} from './move-file-dialog.component'

const NS = 'ns-1'
const projects = [
  { id: 'p1', name: 'Alpha', accessible: true },
  { id: 'p2', name: 'Beta', accessible: true },
  { id: 'p3', name: 'Secret', accessible: false },
]
const place = (scope: 'NAMESPACE' | 'PROJECT', ownerId: string, label = ownerId): FilePlace => ({
  scope,
  ownerId,
  label,
})

describe('filePlaces', () => {
  const base = { namespaceId: NS, namespaceName: 'Acme', projects }

  it('offers a namespace admin the namespace files and every other open project, from a project', () => {
    const places = filePlaces({
      ...base,
      from: place('PROJECT', 'p1'),
      isNamespaceAdmin: true,
      administeredProjectIds: new Set(['p1', 'p2']),
    })

    expect(places.map((p) => `${p.scope}:${p.ownerId}`)).toEqual([`NAMESPACE:${NS}`, 'PROJECT:p2'])
  })

  it('never offers an archived project as a destination, from the namespace files or from another project', () => {
    const withArchived = [...projects, { id: 'p4', name: 'Old', accessible: true, archived: true }]
    const ids = (from: FilePlace) =>
      filePlaces({
        namespaceId: NS,
        namespaceName: 'Acme',
        projects: withArchived,
        from,
        isNamespaceAdmin: true,
        administeredProjectIds: new Set(),
      }).map((p) => p.ownerId)

    expect(ids(place('NAMESPACE', NS))).toEqual(['p1', 'p2'])
    expect(ids(place('PROJECT', 'p1'))).toEqual([NS, 'p2'])
  })

  it('still moves a file out of an archived project, which is only left out as a destination', () => {
    const places = filePlaces({
      namespaceId: NS,
      namespaceName: 'Acme',
      projects: [{ id: 'p4', name: 'Old', accessible: true, archived: true }, ...projects],
      from: place('PROJECT', 'p4'),
      isNamespaceAdmin: true,
      administeredProjectIds: new Set(),
    })

    expect(places.map((p) => p.ownerId)).toEqual([NS, 'p1', 'p2'])
  })

  it('offers a namespace admin every open project from the namespace files, never the place it is in', () => {
    const places = filePlaces({
      ...base,
      from: place('NAMESPACE', NS),
      isNamespaceAdmin: true,
      administeredProjectIds: new Set(),
    })

    expect(places.map((p) => `${p.scope}:${p.ownerId}`)).toEqual(['PROJECT:p1', 'PROJECT:p2'])
  })

  it('never lists a project the caller cannot open', () => {
    const places = filePlaces({
      ...base,
      from: place('NAMESPACE', NS),
      isNamespaceAdmin: true,
      administeredProjectIds: new Set(),
    })

    expect(places.some((p) => p.ownerId === 'p3')).toBe(false)
  })

  it('offers a project admin who is no namespace admin only the projects they also administer', () => {
    const places = filePlaces({
      ...base,
      from: place('PROJECT', 'p1'),
      isNamespaceAdmin: false,
      administeredProjectIds: new Set(['p1', 'p2']),
    })

    expect(places.map((p) => `${p.scope}:${p.ownerId}`)).toEqual(['PROJECT:p2'])
  })

  it('offers nothing from a project the caller does not administer', () => {
    expect(
      filePlaces({
        ...base,
        from: place('PROJECT', 'p1'),
        isNamespaceAdmin: false,
        administeredProjectIds: new Set(['p2']),
      })
    ).toEqual([])
  })

  it('offers a plain member nothing from the namespace files, and never the namespace files as a target', () => {
    expect(
      filePlaces({
        ...base,
        from: place('NAMESPACE', NS),
        isNamespaceAdmin: false,
        administeredProjectIds: new Set(['p1']),
      })
    ).toEqual([])
  })

  it('names the namespace and the project in the labels', () => {
    const places = filePlaces({
      ...base,
      from: place('PROJECT', 'p1'),
      isNamespaceAdmin: true,
      administeredProjectIds: new Set(),
    })

    expect(places.map((p) => p.label)).toEqual(['Namespace files · Acme', 'Project files · Beta'])
  })
})

describe('fileMoveRequest', () => {
  it('keeps the path: source and target carry the same one', () => {
    const file: FileToMove = { from: place('NAMESPACE', NS), path: 'docs/a.md' }

    expect(fileMoveRequest(file, place('PROJECT', 'p1'))).toEqual({
      source: { scope: 'NAMESPACE', ownerId: NS, path: 'docs/a.md' },
      target: { scope: 'PROJECT', ownerId: 'p1', path: 'docs/a.md' },
    })
  })
})

describe('fileMoveErrorMessage', () => {
  const http = (status: number, message?: string) =>
    new HttpErrorResponse({ status, error: message ? { message } : null })

  it('says why, and that nothing was moved when the target exists', () => {
    expect(fileMoveErrorMessage(http(409))).toContain('already exists there. Nothing was moved.')
    expect(fileMoveErrorMessage(http(403))).toBe('You cannot move files between these two places.')
    expect(fileMoveErrorMessage(http(404))).toContain('no longer exists')
    expect(fileMoveErrorMessage(http(400, 'Not a file'))).toBe('Not a file')
    expect(fileMoveErrorMessage(http(500))).toBe('The file could not be moved. Please try again.')
    expect(fileMoveErrorMessage(new Error('x'))).toBe('The file could not be moved. Please try again.')
  })
})

describe('MoveFileDialogComponent', () => {
  const preview = (over: Record<string, unknown> = {}) => ({
    referencingCases: [],
    referencingCaseCount: 0,
    truncated: false,
    ...over,
  })
  const file: FileToMove = { from: place('NAMESPACE', NS, 'Namespace files · Acme'), path: 'docs/a.md' }
  const places = [place('PROJECT', 'p1', 'Project files · Alpha'), place('PROJECT', 'p2', 'Project files · Beta')]

  let api: { previewFileMove: jest.Mock; moveFile: jest.Mock }
  let fixture: ComponentFixture<MoveFileDialogComponent>
  let moved: unknown[]
  let cancelled: number

  function render(): void {
    api = {
      previewFileMove: jest.fn().mockReturnValue(of(preview())),
      moveFile: jest.fn().mockReturnValue(of({})),
    }
    TestBed.configureTestingModule({
      imports: [MoveFileDialogComponent],
      providers: [{ provide: ProjectApiService, useValue: api }],
    })
    fixture = TestBed.createComponent(MoveFileDialogComponent)
    moved = []
    cancelled = 0
    fixture.componentInstance.moved.subscribe((value) => moved.push(value))
    fixture.componentInstance.cancelled.subscribe(() => cancelled++)
    fixture.componentRef.setInput('file', file)
    fixture.componentRef.setInput('places', places)
    fixture.componentRef.setInput('open', true)
    fixture.detectChanges()
  }

  const host = () => fixture.nativeElement as HTMLElement
  const radios = () => Array.from(host().querySelectorAll<HTMLInputElement>('input[type="radio"]'))
  const choose = (index: number) => {
    radios()[index].dispatchEvent(new Event('change'))
    fixture.detectChanges()
  }
  const moveButton = () => host().querySelector('.move-file-dialog__button--confirm') as HTMLButtonElement

  afterEach(() => TestBed.resetTestingModule())

  it('names the file and where it is, and lists the places', () => {
    render()

    expect(host().querySelector('.ds-dialog__title')?.textContent).toContain('a.md')
    expect(host().textContent).toContain('From Namespace files · Acme')
    expect(radios()).toHaveLength(2)
  })

  it('says there is nowhere to move it to when no place is offered', () => {
    render()
    fixture.componentRef.setInput('places', [])
    fixture.detectChanges()

    expect(host().textContent).toContain('no other place you can move this file to')
    expect(radios()).toHaveLength(0)
  })

  it('cannot move before a place is chosen and its preview shown', () => {
    render()

    expect(moveButton().disabled).toBe(true)
  })

  it('previews the choice with source and target, changing nothing', () => {
    render()

    choose(0)

    expect(api.previewFileMove).toHaveBeenCalledWith({
      source: { scope: 'NAMESPACE', ownerId: NS, path: 'docs/a.md' },
      target: { scope: 'PROJECT', ownerId: 'p1', path: 'docs/a.md' },
    })
    expect(api.moveFile).not.toHaveBeenCalled()
    expect(moveButton().disabled).toBe(false)
  })

  it('says no case refers to the file', () => {
    render()

    choose(0)

    expect(host().textContent).toContain('No case refers to this file.')
  })

  it('lists the cases that refer to the file, with the warning that the references may no longer work', () => {
    render()
    api.previewFileMove.mockReturnValue(
      of(
        preview({
          referencingCases: [
            { id: 'c1', title: 'Quarterly review' },
            { id: 'c2', title: '' },
          ],
          referencingCaseCount: 2,
        })
      )
    )

    choose(0)

    expect(host().textContent).toContain('References to this file in these cases may no longer work')
    expect(host().textContent).toContain('Quarterly review')
    expect(host().textContent).toContain('c2')
  })

  it('uses the singular for one case, and counts the ones not listed when truncated', () => {
    render()
    api.previewFileMove.mockReturnValue(
      of(preview({ referencingCases: [{ id: 'c1', title: 'One' }], referencingCaseCount: 31, truncated: true }))
    )

    choose(0)

    expect(host().textContent).toContain('And 30 more.')
  })

  it('moves, then gives back where from, where to and which file', () => {
    render()
    choose(1)

    moveButton().click()

    expect(api.moveFile).toHaveBeenCalledWith({
      source: { scope: 'NAMESPACE', ownerId: NS, path: 'docs/a.md' },
      target: { scope: 'PROJECT', ownerId: 'p2', path: 'docs/a.md' },
    })
    expect(moved).toEqual([{ from: file.from, to: places[1], path: 'docs/a.md' }])
  })

  it('shows a name already used at the destination inline, and stays open', () => {
    render()
    choose(0)
    api.moveFile.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 409 })))

    moveButton().click()
    fixture.detectChanges()

    expect(host().querySelector('[role="alert"]')?.textContent).toContain('already exists there')
    expect(moved).toEqual([])
    expect(moveButton().disabled).toBe(false)
  })

  it('shows the refusal of the preview and keeps Move disabled', () => {
    render()
    api.previewFileMove.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 403 })))

    choose(0)

    expect(host().querySelector('[role="alert"]')?.textContent).toContain('You cannot move files')
    expect(moveButton().disabled).toBe(true)
  })

  it('applies only the answer to the latest choice', () => {
    render()
    const first = new Subject<unknown>()
    api.previewFileMove.mockReturnValueOnce(first)
    choose(0)
    api.previewFileMove.mockReturnValueOnce(
      of(preview({ referencingCases: [{ id: 'c9', title: 'Second' }], referencingCaseCount: 1 }))
    )
    choose(1)

    first.next(preview({ referencingCases: [{ id: 'c8', title: 'First' }], referencingCaseCount: 1 }))
    fixture.detectChanges()

    expect(host().textContent).toContain('Second')
    expect(host().textContent).not.toContain('First')
  })

  it('sends one move while the first is pending, and cannot be cancelled meanwhile', () => {
    render()
    choose(0)
    api.moveFile.mockReturnValue(new Subject())

    moveButton().click()
    moveButton().click()
    ;(host().querySelector('.ds-dialog__backdrop') as HTMLElement).click()

    expect(api.moveFile).toHaveBeenCalledTimes(1)
    expect(cancelled).toBe(0)
  })

  it('cancels from the button and from the backdrop', () => {
    render()
    ;(host().querySelector('.move-file-dialog__button--cancel') as HTMLButtonElement).click()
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

    it('starts on the first radio', async () => {
      render()
      await settle()

      expect(document.activeElement).toBe(radios()[0])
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
    choose(0)

    fixture.componentRef.setInput('open', false)
    fixture.detectChanges()
    fixture.componentRef.setInput('open', true)
    fixture.detectChanges()

    expect(moveButton().disabled).toBe(true)
    expect(radios().some((radio) => radio.checked)).toBe(false)
  })
})
