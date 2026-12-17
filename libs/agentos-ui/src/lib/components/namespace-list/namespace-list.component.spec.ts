import { signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { Router } from '@angular/router'
import { NamespaceControllerService, NamespaceListItem, User } from '@whoz-oss/agentos-api-client'
import { UserStateService } from '../../services/user-state.service'
import { defer, from, Observable, of, Subject, throwError } from 'rxjs'
import { NamespaceListComponent } from './namespace-list.component'

type Internals = {
  open: (ns: NamespaceListItem) => void
  configure: (ns: NamespaceListItem) => void
  openCreateForm: () => void
  confirmDelete: (ns: NamespaceListItem) => void
  setFavorite: (ns: NamespaceListItem) => void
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
    /** The answers of the successive loads of the list; the last one is repeated, the first default is `namespaces`. */
    listResults?: Observable<NamespaceListItem[]>[]
    superAdmin?: boolean
  } = {}
) {
  const router = { navigate: jest.fn() }
  const deleteNamespace = jest.fn(() => options.deleteResult ?? of(undefined))
  const starNamespace = jest.fn((_id: string) => options.starResult ?? of(undefined))
  const unstarNamespace = jest.fn(() => options.starResult ?? of(undefined))
  let loads = 0
  const listAllNamespace = jest.fn(() => {
    const results = options.listResults
    if (!results) return from(Promise.resolve(options.namespaces ?? [platform]))
    return results[Math.min(loads++, results.length - 1)]
  })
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
  expect(router.navigate).toHaveBeenCalledWith(['/agentos', 'ns-1', 'edit'])
})

it('opens the cases of a namespace from the Open action', async () => {
  const { component, router } = await render()

  component.open(platform)

  expect(router.navigate).toHaveBeenCalledWith(['/agentos/home'], { queryParams: { ns: 'ns-1' } })
})

it('navigates to the edit namespace page from the Configure action', async () => {
  const { component, router } = await render()

  component.configure(platform)

  expect(router.navigate).toHaveBeenCalledWith(['/agentos', 'ns-1', 'edit'])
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

describe('star (default namespace)', () => {
  const LABEL = 'Default namespace when accessing Coday'
  const alpha = { ...platform, id: 'a', name: 'Alpha' } as NamespaceListItem
  const bravo = { ...platform, id: 'b', name: 'Bravo' } as NamespaceListItem
  const charlie = { ...platform, id: 'c', name: 'Charlie' } as NamespaceListItem

  const rowNames = (root: HTMLElement): string[] =>
    Array.from<HTMLElement>(root.querySelectorAll('tbody tr td:first-child')).map((cell) => cell.textContent!.trim())
  const starOf = (root: HTMLElement, name: string): HTMLButtonElement =>
    Array.from<HTMLElement>(root.querySelectorAll('tbody tr'))
      .find((row) => row.querySelector('td')!.textContent!.trim() === name)!
      .querySelector<HTMLButtonElement>('button[aria-pressed]')!
  const pressed = (root: HTMLElement): string[] =>
    Array.from(root.querySelectorAll<HTMLButtonElement>('tbody button[aria-pressed="true"]')).map(
      (button) => button.closest('tr')!.querySelector('td')!.textContent!.trim()
    )

  it('lists the favorite first and the others alphabetically', async () => {
    const { fixture } = await render({ namespaces: [alpha, { ...charlie, favorite: true }, bravo] })

    expect(rowNames(fixture.nativeElement)).toEqual(['Charlie', 'Alpha', 'Bravo'])
  })

  it('keeps the favorite first under a filter it matches', async () => {
    const { fixture } = await render({
      namespaces: [{ ...alpha, name: 'Team Alpha' }, { ...bravo, name: 'Team Zulu', favorite: true }, charlie],
    })
    const filter = fixture.nativeElement.querySelector('input') as HTMLInputElement

    filter.value = 'team'
    filter.dispatchEvent(new Event('input'))
    fixture.detectChanges()

    expect(rowNames(fixture.nativeElement)).toEqual(['Team Zulu', 'Team Alpha'])
  })

  it('has the same tooltip and accessible label on every star', async () => {
    const { fixture } = await render({ namespaces: [alpha, { ...bravo, favorite: true }] })

    const stars = Array.from<HTMLButtonElement>(fixture.nativeElement.querySelectorAll('tbody button[aria-pressed]'))
    expect(stars).toHaveLength(2)
    for (const star of stars) {
      expect(star.getAttribute('title')).toBe(LABEL)
      expect(star.getAttribute('aria-label')).toBe(LABEL)
    }
  })

  it('moves the star at once: exactly one pressed star, the new favorite first, and calls starNamespace', async () => {
    const { fixture, starNamespace, unstarNamespace } = await render({ namespaces: [{ ...alpha, favorite: true }, bravo] })
    expect(pressed(fixture.nativeElement)).toEqual(['Alpha'])

    starOf(fixture.nativeElement, 'Bravo').click()
    fixture.detectChanges()

    expect(starNamespace).toHaveBeenCalledWith('b')
    expect(unstarNamespace).not.toHaveBeenCalled()
    expect(pressed(fixture.nativeElement)).toEqual(['Bravo'])
    expect(rowNames(fixture.nativeElement)).toEqual(['Bravo', 'Alpha'])
  })

  it('does nothing when the favorite is clicked: no request, no change', async () => {
    const { fixture, starNamespace, unstarNamespace, router } = await render({
      namespaces: [{ ...alpha, favorite: true }, bravo],
    })

    starOf(fixture.nativeElement, 'Alpha').click()
    fixture.detectChanges()

    expect(starNamespace).not.toHaveBeenCalled()
    expect(unstarNamespace).not.toHaveBeenCalled()
    expect(router.navigate).not.toHaveBeenCalled()
    expect(pressed(fixture.nativeElement)).toEqual(['Alpha'])
  })

  it('does not open the namespace when its star is clicked', async () => {
    const { fixture, router } = await render()

    starOf(fixture.nativeElement, 'Platform').click()

    expect(router.navigate).not.toHaveBeenCalled()
  })

  it('puts the previous favorite back and shows the failure when the server refuses', async () => {
    const { fixture, component } = await render({
      namespaces: [{ ...alpha, favorite: true }, bravo],
      starResult: throwError(() => ({ status: 403 })),
    })

    starOf(fixture.nativeElement, 'Bravo').click()
    fixture.detectChanges()

    expect(pressed(fixture.nativeElement)).toEqual(['Alpha'])
    expect(rowNames(fixture.nativeElement)).toEqual(['Alpha', 'Bravo'])
    expect(component.starError()).toBe('Changing the default namespace to "Bravo" failed. Try again.')
    expect(fixture.nativeElement.querySelector('[role=alert]').textContent).toContain('Changing the default namespace')
  })

  it('clears the failure message on the next accepted attempt', async () => {
    const { fixture, component, starNamespace } = await render({
      namespaces: [{ ...alpha, favorite: true }, bravo],
      starResult: throwError(() => ({ status: 500 })),
    })
    component.setFavorite(bravo)
    expect(component.starError()).not.toBeNull()

    starNamespace.mockReturnValue(of(undefined))
    component.setFavorite(bravo)
    fixture.detectChanges()

    expect(component.starError()).toBeNull()
    expect(pressed(fixture.nativeElement)).toEqual(['Bravo'])
  })

  it('runs one save at a time, and accepts a click again once it ended', async () => {
    const answer$ = new Subject<void>()
    const { fixture, component, starNamespace } = await render({
      namespaces: [{ ...alpha, favorite: true }, bravo, charlie],
      starResult: answer$,
    })

    component.setFavorite(bravo)
    component.setFavorite(charlie)

    expect(starNamespace).toHaveBeenCalledTimes(1)
    expect(starNamespace).toHaveBeenCalledWith('b')

    answer$.error(new Error('boom'))
    fixture.detectChanges()
    expect(pressed(fixture.nativeElement)).toEqual(['Alpha'])

    starNamespace.mockReturnValue(of(undefined))
    component.setFavorite(charlie)

    expect(starNamespace).toHaveBeenLastCalledWith('c')
    expect(component.namespaces().filter((ns) => ns.favorite).map((ns) => ns.id)).toEqual(['c'])
  })

  describe('when the list is reloaded during a pending save', () => {
    // Alpha is the favorite, Bravo is being starred, then Alpha is deleted: the reload says Charlie is the favorite.
    const setup = async () => {
      const answer$ = new Subject<void>()
      const rendered = await render({
        listResults: [of([{ ...alpha, favorite: true }, bravo, charlie]), of([bravo, { ...charlie, favorite: true }])],
        starResult: answer$,
      })
      rendered.fixture.detectChanges()
      rendered.component.setFavorite(bravo)
      rendered.component.deletion.request('a')
      rendered.component.confirmDelete(alpha)
      rendered.fixture.detectChanges()
      return { ...rendered, answer$ }
    }

    it('keeps the reloaded favorite when the save fails, and shows the error', async () => {
      const { fixture, component, answer$ } = await setup()
      expect(rowNames(fixture.nativeElement)).toEqual(['Charlie', 'Bravo'])

      answer$.error(new Error('boom'))
      fixture.detectChanges()

      expect(pressed(fixture.nativeElement)).toEqual(['Charlie'])
      expect(component.starError()).toBe('Changing the default namespace to "Bravo" failed. Try again.')
    })

    it('applies the favorite again when the save succeeds', async () => {
      const { fixture, answer$ } = await setup()

      answer$.next(undefined)
      answer$.complete()
      fixture.detectChanges()

      expect(pressed(fixture.nativeElement)).toEqual(['Bravo'])
      expect(rowNames(fixture.nativeElement)).toEqual(['Bravo', 'Charlie'])
    })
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
