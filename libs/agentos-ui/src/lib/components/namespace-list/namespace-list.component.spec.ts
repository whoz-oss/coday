import { signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { Router } from '@angular/router'
import { NamespaceControllerService, NamespaceListItem, User } from '@whoz-oss/agentos-api-client'
import { UserStateService } from '../../services/user-state.service'
import { defer, from, of, throwError } from 'rxjs'
import { NamespaceListComponent } from './namespace-list.component'

type Internals = {
  open: (ns: NamespaceListItem) => void
  configure: (ns: NamespaceListItem) => void
  openCreateForm: () => void
  confirmDelete: (ns: NamespaceListItem) => void
  toggleStar: (ns: NamespaceListItem) => void
  starError: () => string | null
  namespaces: () => NamespaceListItem[]
  deletion: { request: (id: string) => void; error: () => string | null }
}

const platform = {
  id: 'ns-1',
  name: 'Platform',
  description: 'Main namespace',
  defaultAgentName: 'coday',
  favorite: false,
  personal: false,
} as NamespaceListItem

async function render(
  options: {
    namespaces?: NamespaceListItem[]
    deleteResult?: unknown
    starResult?: unknown
    superAdmin?: boolean
  } = {}
) {
  const router = { navigate: jest.fn() }
  const deleteNamespace = jest.fn(() => options.deleteResult ?? of(undefined))
  const starNamespace = jest.fn(() => options.starResult ?? of(undefined))
  const unstarNamespace = jest.fn(() => options.starResult ?? of(undefined))
  const listAllNamespace = jest.fn(() => from(Promise.resolve(options.namespaces ?? [platform])))
  const currentUser = signal<User | null>({ id: 'me', externalId: 'me', isAdmin: options.superAdmin ?? true } as User)
  const userState = { currentUser, loadMe: jest.fn(() => of(currentUser())) }
  TestBed.configureTestingModule({
    imports: [NamespaceListComponent],
    providers: [
      { provide: Router, useValue: router },
      { provide: UserStateService, useValue: userState },
      {
        provide: NamespaceControllerService,
        useValue: { listAllNamespace, deleteNamespace, starNamespace, unstarNamespace },
      },
    ],
  })
  const fixture = TestBed.createComponent(NamespaceListComponent)
  fixture.detectChanges()
  await fixture.whenStable()
  fixture.detectChanges()
  return {
    fixture,
    router,
    deleteNamespace,
    starNamespace,
    unstarNamespace,
    listAllNamespace,
    component: fixture.componentInstance as unknown as Internals,
  }
}

it('renders one table row per namespace, with its description and default agent', async () => {
  const { fixture } = await render()
  const rows = fixture.nativeElement.querySelectorAll('tbody tr')

  expect(rows).toHaveLength(1)
  expect(rows[0].textContent).toContain('Platform')
  expect(rows[0].textContent).toContain('Main namespace')
  expect(rows[0].textContent).toContain('coday')
})

it('says so when there is no namespace yet', async () => {
  const { fixture } = await render({ namespaces: [] })

  expect(fixture.nativeElement.querySelector('table')).toBeNull()
  expect(fixture.nativeElement.textContent).toContain('No namespaces yet')
})

it('lists the namespaces in alphabetical order, whatever the order of the response', async () => {
  const { fixture } = await render({
    namespaces: [
      { id: 'b', name: 'beta' },
      { id: 'c', name: 'ns 10' },
      { id: 'a', name: 'Alpha' },
      { id: 'd', name: 'ns 2' },
    ] as NamespaceListItem[],
  })
  const names = Array.from<HTMLElement>(fixture.nativeElement.querySelectorAll('tbody tr td:first-child')).map((cell) =>
    cell.textContent?.trim()
  )

  expect(names).toEqual(['Alpha', 'beta', 'ns 2', 'ns 10'])
})

it('opens the namespace when its row is clicked', async () => {
  const { fixture, router } = await render()

  fixture.nativeElement.querySelector('tbody tr').click()

  expect(router.navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-1' } })
})

it('does not open the namespace when an action of its row is clicked', async () => {
  const { fixture, router } = await render()
  const configure = Array.from<HTMLButtonElement>(fixture.nativeElement.querySelectorAll('tbody button')).find(
    (button) => button.textContent?.trim() === 'Configure'
  )

  configure?.click()

  expect(router.navigate).toHaveBeenCalledTimes(1)
  expect(router.navigate).toHaveBeenCalledWith(['/agentos', 'ns-1'])
})

it('opens the cases of a namespace from the Open action', async () => {
  const { component, router } = await render()

  component.open(platform)

  expect(router.navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-1' } })
})

it('navigates to the namespace settings root from the Configure action', async () => {
  const { component, router } = await render()

  component.configure(platform)

  expect(router.navigate).toHaveBeenCalledWith(['/agentos', 'ns-1'])
})

it('navigates to the create page from the New namespace button', async () => {
  const { fixture, router } = await render()

  fixture.nativeElement.querySelector('button.ds-button--primary').click()

  expect(router.navigate).toHaveBeenCalledWith(['/agentos/namespaces/new'])
})

describe('New namespace visibility', () => {
  const newNamespaceButton = (root: HTMLElement) =>
    Array.from<HTMLButtonElement>(root.querySelectorAll('button')).find(
      (button) => button.textContent?.trim() === 'New namespace'
    )

  it('shows New namespace to a Super Admin', async () => {
    const { fixture } = await render({ superAdmin: true })

    expect(newNamespaceButton(fixture.nativeElement)).toBeDefined()
  })

  it('hides New namespace from a non-Super Admin', async () => {
    const { fixture } = await render({ superAdmin: false })

    expect(newNamespaceButton(fixture.nativeElement)).toBeUndefined()
  })

  it('does not invite a non-Super Admin to create one when the list is empty', async () => {
    const { fixture } = await render({ namespaces: [], superAdmin: false })

    expect(fixture.nativeElement.textContent).toContain('No namespaces yet.')
    expect(fixture.nativeElement.textContent).not.toContain('Create one')
  })

  it('keeps the row actions for a non-Super Admin', async () => {
    const { fixture, router } = await render({ superAdmin: false })

    fixture.nativeElement.querySelector('tbody tr').click()

    expect(router.navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-1' } })
  })
})

describe('star', () => {
  const starButton = (root: HTMLElement, label: string): HTMLButtonElement =>
    root.querySelector<HTMLButtonElement>(`button[aria-label="${label}"]`)!

  it('stars a namespace at once and calls starNamespace', async () => {
    const { fixture, starNamespace, unstarNamespace, component } = await render()

    starButton(fixture.nativeElement, 'Star Platform').click()
    fixture.detectChanges()

    expect(starNamespace).toHaveBeenCalledWith('ns-1')
    expect(unstarNamespace).not.toHaveBeenCalled()
    expect(component.namespaces()[0].favorite).toBe(true)
    expect(starButton(fixture.nativeElement, 'Unstar Platform').getAttribute('aria-pressed')).toBe('true')
  })

  it('unstars a starred namespace and calls unstarNamespace', async () => {
    const { fixture, starNamespace, unstarNamespace, component } = await render({
      namespaces: [{ ...platform, favorite: true }],
    })

    starButton(fixture.nativeElement, 'Unstar Platform').click()
    fixture.detectChanges()

    expect(unstarNamespace).toHaveBeenCalledWith('ns-1')
    expect(starNamespace).not.toHaveBeenCalled()
    expect(component.namespaces()[0].favorite).toBe(false)
  })

  it('does not open the namespace when its star is clicked', async () => {
    const { fixture, router } = await render()

    starButton(fixture.nativeElement, 'Star Platform').click()

    expect(router.navigate).not.toHaveBeenCalled()
  })

  it('only changes the star of the namespace it was clicked on', async () => {
    const { fixture, component } = await render({
      namespaces: [
        { ...platform, id: 'a', name: 'Alpha' },
        { ...platform, id: 'b', name: 'Bravo' },
      ],
    })

    starButton(fixture.nativeElement, 'Star Bravo').click()

    expect(component.namespaces().map((ns) => [ns.name, ns.favorite])).toEqual([
      ['Alpha', false],
      ['Bravo', true],
    ])
  })

  it('puts the star back and shows the failure when the server refuses', async () => {
    const { fixture, component } = await render({ starResult: throwError(() => ({ status: 403 })) })

    starButton(fixture.nativeElement, 'Star Platform').click()
    fixture.detectChanges()

    expect(component.namespaces()[0].favorite).toBe(false)
    expect(component.starError()).toBe('Updating the favorite of "Platform" failed. Try again.')
    expect(fixture.nativeElement.querySelector('[role=alert]').textContent).toContain('Updating the favorite')
  })

  it('clears the failure message on the next attempt', async () => {
    const { component, starNamespace } = await render({ starResult: throwError(() => ({ status: 500 })) })
    component.toggleStar(platform)
    expect(component.starError()).not.toBeNull()

    starNamespace.mockReturnValue(of(undefined))
    component.toggleStar(platform)

    expect(component.starError()).toBeNull()
  })
})

describe('deletion', () => {
  it('does not delete before the inline confirmation was requested', async () => {
    // The request is built eagerly by the component, so what matters is whether it is subscribed to.
    const sent = jest.fn()
    const { component } = await render({
      deleteResult: defer(() => {
        sent()
        return of(undefined)
      }),
    })

    component.confirmDelete(platform)

    expect(sent).not.toHaveBeenCalled()
  })

  it('deletes the namespace once the confirmation was requested, then reloads the list', async () => {
    const { component, deleteNamespace, listAllNamespace } = await render()

    component.deletion.request('ns-1')
    component.confirmDelete(platform)

    expect(deleteNamespace).toHaveBeenCalledWith('ns-1')
    expect(listAllNamespace).toHaveBeenCalledTimes(2)
  })

  it('shows the failure instead of swallowing it', async () => {
    const { component } = await render({ deleteResult: throwError(() => ({ status: 500 })) })

    component.deletion.request('ns-1')
    component.confirmDelete(platform)

    expect(component.deletion.error()).toBe('Deleting "Platform" failed. Try again.')
  })
})

describe('Delete visibility', () => {
  it('offers Delete to a Super Admin', async () => {
    const { fixture } = await render({ superAdmin: true })

    expect(fixture.nativeElement.querySelector('agentos-row-delete-action')).not.toBeNull()
  })

  it('hides Delete from a non-Super Admin (the server answers SUPER_ADMIN only)', async () => {
    const { fixture } = await render({ superAdmin: false })

    expect(fixture.nativeElement.querySelector('agentos-row-delete-action')).toBeNull()
  })
})
