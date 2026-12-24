import { HttpErrorResponse } from '@angular/common/http'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import type { ProjectDeletionPreview } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { ProjectStateService } from '../../services/project-state.service'
import { DeleteProjectDialogComponent } from './delete-project-dialog.component'

describe('DeleteProjectDialogComponent', () => {
  const preview = (over: Partial<ProjectDeletionPreview> = {}): ProjectDeletionPreview => ({
    caseCount: 3,
    runningCaseCount: 0,
    runningCases: [],
    memberCount: 2,
    guestCount: 1,
    fileCount: 4,
    folderCount: 1,
    ...over,
  })

  let state: { deletionPreview: jest.Mock; delete: jest.Mock }
  let fixture: ComponentFixture<DeleteProjectDialogComponent>
  let deleted: string[]
  let cancelled: number

  function render(open = true): void {
    state = {
      deletionPreview: jest.fn().mockReturnValue(of(preview())),
      delete: jest.fn().mockReturnValue(of(undefined)),
    }
    TestBed.configureTestingModule({
      imports: [DeleteProjectDialogComponent],
      providers: [{ provide: ProjectStateService, useValue: state }],
    })
    fixture = TestBed.createComponent(DeleteProjectDialogComponent)
    deleted = []
    cancelled = 0
    fixture.componentInstance.deleted.subscribe((id) => deleted.push(id))
    fixture.componentInstance.cancelled.subscribe(() => cancelled++)
    fixture.componentRef.setInput('projectId', 'p-1')
    fixture.componentRef.setInput('projectName', 'Alpha')
    fixture.componentRef.setInput('open', open)
    fixture.detectChanges()
  }

  const host = () => fixture.nativeElement as HTMLElement
  const deleteButton = () => host().querySelector('.delete-project-dialog__button--danger') as HTMLButtonElement | null
  const nameField = () => host().querySelector('input') as HTMLInputElement
  const type = (text: string) => {
    nameField().value = text
    nameField().dispatchEvent(new Event('input'))
    fixture.detectChanges()
  }

  afterEach(() => TestBed.resetTestingModule())

  describe('what it shows', () => {
    it('draws nothing while closed, and asks the server nothing', () => {
      render(false)

      expect(host().querySelector('.ds-dialog__panel')).toBeNull()
      expect(state.deletionPreview).not.toHaveBeenCalled()
    })

    it('asks what the deletion removes as it opens, and names the project in the heading', () => {
      render()

      expect(state.deletionPreview).toHaveBeenCalledWith('p-1')
      expect(host().querySelector('.ds-dialog__title')?.textContent).toContain('Alpha')
    })

    it('puts the focus on the name field once the preview is loaded', async () => {
      render()
      fixture.detectChanges()
      await fixture.whenStable()
      fixture.detectChanges()

      expect(document.activeElement).toBe(nameField())
    })

    it('warns that it cannot be undone and lists what goes: cases, members, guests, files', () => {
      render()
      const text = host().textContent ?? ''

      expect(text).toContain('This cannot be undone.')
      const lines = Array.from(host().querySelectorAll('.delete-project-dialog__consequences li')).map((li) =>
        li.querySelector('strong')?.textContent?.trim()
      )
      expect(lines).toEqual(['3 cases', '2 members', '1 guest', '4 files and 1 folder'])
      expect(text).toContain('permanently deleted')
      expect(text).toContain('cannot be restored from Coday')
    })

    it('says the agents and the integrations of the namespace are not affected', () => {
      render()

      expect(host().textContent).toContain('The agents and the integrations of the namespace are not affected.')
    })

    it('says it is checking while the preview loads, and offers no delete until it is there', () => {
      const pending = new Subject<ProjectDeletionPreview>()
      render(false)
      state.deletionPreview.mockReturnValue(pending)
      fixture.componentRef.setInput('open', true)
      fixture.detectChanges()

      expect(host().textContent).toContain('Checking what the deletion removes')
      expect(deleteButton()).toBeNull()

      pending.next(preview())
      fixture.detectChanges()
      expect(host().textContent).not.toContain('Checking what the deletion removes')
      expect(deleteButton()).not.toBeNull()
    })
  })

  describe('the confirmation', () => {
    it('keeps the danger button disabled until the name of the project is typed', () => {
      render()

      expect(deleteButton()?.disabled).toBe(true)
      type('Alph')
      expect(deleteButton()?.disabled).toBe(true)
      type('alpha')
      expect(deleteButton()?.disabled).toBe(true)
      type('Alpha')
      expect(deleteButton()?.disabled).toBe(false)
    })

    it('ignores the spaces around the name typed, and enables nothing for an empty field', () => {
      render()

      type('  Alpha  ')
      expect(deleteButton()?.disabled).toBe(false)
      type('')
      expect(deleteButton()?.disabled).toBe(true)
    })

    it('deletes nothing when the name does not match, whatever is clicked', () => {
      render()
      type('Beta')

      deleteButton()?.click()
      ;(fixture.componentInstance as unknown as { onDelete(): void }).onDelete()

      expect(state.delete).not.toHaveBeenCalled()
    })

    it('deletes the project once its name is typed, and says so to the host', () => {
      render()
      type('Alpha')

      deleteButton()?.click()

      expect(state.delete).toHaveBeenCalledWith('p-1')
      expect(deleted).toEqual(['p-1'])
    })

    it('starts again with an empty field each time it opens', () => {
      render()
      type('Alpha')
      fixture.componentRef.setInput('open', false)
      fixture.detectChanges()

      fixture.componentRef.setInput('open', true)
      fixture.detectChanges()

      expect(nameField().value).toBe('')
      expect(deleteButton()?.disabled).toBe(true)
    })

    it('disables everything while the delete is under way, and cannot be cancelled', () => {
      render()
      const pending = new Subject<void>()
      state.delete.mockReturnValue(pending)
      type('Alpha')

      deleteButton()?.click()
      fixture.detectChanges()

      expect(host().textContent).toContain('Deleting the project')
      expect(deleteButton()?.disabled).toBe(true)
      expect(nameField().disabled).toBe(true)
      ;(host().querySelector('.delete-project-dialog__button--cancel') as HTMLButtonElement).click()
      expect(cancelled).toBe(0)
    })
  })

  describe('a project with a running case', () => {
    const running = (n: number) =>
      Array.from({ length: n }, (_, i) => ({ id: `c-${i}`, title: `Running ${i}`, projectId: 'p-1' }))

    it('names the cases to stop and offers no delete, nor a field to type in', () => {
      render()
      state.deletionPreview.mockReturnValue(of(preview({ runningCaseCount: 2, runningCases: running(2) })))
      ;(fixture.componentInstance as unknown as { load(): void }).load()
      fixture.detectChanges()

      expect(host().textContent).toContain('cannot be deleted while cases are running')
      expect(Array.from(host().querySelectorAll('.delete-project-dialog__list li')).map((li) => li.textContent)).toEqual([
        'Running 0',
        'Running 1',
      ])
      expect(deleteButton()).toBeNull()
      expect(host().querySelector('input')).toBeNull()
    })

    it('says how many more there are than the server names', () => {
      render()
      state.deletionPreview.mockReturnValue(of(preview({ runningCaseCount: 25, runningCases: running(20) })))
      ;(fixture.componentInstance as unknown as { load(): void }).load()
      fixture.detectChanges()

      expect(host().querySelector('.delete-project-dialog__more')?.textContent).toContain('5 more')
    })

    it('reloads the preview on "Check again", and offers the delete once nothing runs', () => {
      render()
      state.deletionPreview.mockReturnValueOnce(of(preview({ runningCaseCount: 1, runningCases: running(1) })))
      ;(fixture.componentInstance as unknown as { load(): void }).load()
      fixture.detectChanges()
      expect(deleteButton()).toBeNull()

      state.deletionPreview.mockReturnValue(of(preview()))
      ;(host().querySelector('.delete-project-dialog__button--check') as HTMLButtonElement).click()
      fixture.detectChanges()

      expect(deleteButton()).not.toBeNull()
    })

    it('cannot delete, even through the component, while a case runs', () => {
      render()
      state.deletionPreview.mockReturnValue(of(preview({ runningCaseCount: 1, runningCases: running(1) })))
      ;(fixture.componentInstance as unknown as { load(): void }).load()
      type('Alpha')

      ;(fixture.componentInstance as unknown as { onDelete(): void }).onDelete()

      expect(state.delete).not.toHaveBeenCalled()
    })
  })

  describe('when the server refuses', () => {
    const failure = (status: number) => throwError(() => new HttpErrorResponse({ status }))

    it('says a case started meanwhile, and shows which, when the delete answers 409', () => {
      render()
      type('Alpha')
      state.delete.mockReturnValue(failure(409))
      state.deletionPreview.mockReturnValue(
        of(preview({ runningCaseCount: 1, runningCases: [{ id: 'c-9', title: 'Just started', projectId: 'p-1' }] }))
      )

      deleteButton()?.click()
      fixture.detectChanges()

      expect(deleted).toEqual([])
      expect(host().querySelector('.delete-project-dialog__error')?.textContent).toContain('running')
      expect(host().textContent).toContain('Just started')
      expect(deleteButton()).toBeNull()
    })

    it('says the project is gone when it answers 404, and keeps the dialog open', () => {
      render()
      type('Alpha')
      state.delete.mockReturnValue(failure(404))

      deleteButton()?.click()
      fixture.detectChanges()

      expect(deleted).toEqual([])
      expect(host().querySelector('.delete-project-dialog__error')?.textContent).toContain('no longer')
    })

    it('says it failed on any other error, and lets the user try again', () => {
      render()
      type('Alpha')
      state.delete.mockReturnValue(failure(500))

      deleteButton()?.click()
      fixture.detectChanges()

      expect(host().querySelector('.delete-project-dialog__error')?.textContent).toContain('could not be deleted')
      expect(deleteButton()?.disabled).toBe(false)
    })

    it('says so when the preview cannot be loaded, and offers no delete', () => {
      render(false)
      state.deletionPreview.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 404 })))
      fixture.componentRef.setInput('open', true)
      fixture.detectChanges()

      expect(host().querySelector('.delete-project-dialog__error')?.textContent).toContain('no longer')
      expect(deleteButton()).toBeNull()
    })
  })

  describe('cancelling', () => {
    it('reports a click on Cancel, on the backdrop and on Escape', () => {
      render()

      ;(host().querySelector('.delete-project-dialog__button--cancel') as HTMLButtonElement).click()
      ;(host().querySelector('.ds-dialog__backdrop') as HTMLElement).click()
      ;(host().querySelector('.ds-dialog__backdrop') as HTMLElement).dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Escape' })
      )

      expect(cancelled).toBe(3)
      expect(state.delete).not.toHaveBeenCalled()
    })

    it('does not cancel on a click inside the dialog', () => {
      render()

      ;(host().querySelector('.ds-dialog__panel') as HTMLElement).click()

      expect(cancelled).toBe(0)
    })
  })
})
