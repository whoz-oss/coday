import { TestBed } from '@angular/core/testing'
import { UserControllerService } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { UserAdminStateService } from './user-admin-state.service'

const user = (id: string) => ({ id, isAdmin: false })
const page = (ids: string[], next: string | null) => ({ data: ids.map(user), metadata: { next } })
const count = (totalCount: number) => ({ totalCount })

describe('UserAdminStateService', () => {
  let api: {
    listUser: jest.Mock
    countUser: jest.Mock
    getByIdUser: jest.Mock
    updateUser: jest.Mock
    deleteUser: jest.Mock
  }
  let state: UserAdminStateService

  beforeEach(() => {
    api = {
      listUser: jest.fn(),
      countUser: jest.fn().mockReturnValue(of(count(0))),
      getByIdUser: jest.fn(),
      updateUser: jest.fn(),
      deleteUser: jest.fn(),
    }
    TestBed.configureTestingModule({ providers: [{ provide: UserControllerService, useValue: api }] })
    state = TestBed.inject(UserAdminStateService)
  })

  it('loads the first page, then appends with the cursor until it is null', () => {
    api.listUser.mockReturnValueOnce(of(page(['u1', 'u2'], 'c1'))).mockReturnValueOnce(of(page(['u3'], null)))
    api.countUser.mockReturnValue(of(count(3)))

    state.reset(null, '')
    expect(api.listUser).toHaveBeenLastCalledWith({ filters: { namespaceId: undefined, fullText: undefined } })
    expect(state.users().map((u) => u.id)).toEqual(['u1', 'u2'])
    expect(state.totalCount()).toBe(3)

    state.loadMore()
    expect(api.listUser).toHaveBeenLastCalledWith(expect.objectContaining({ next: 'c1' }))
    expect(state.users().map((u) => u.id)).toEqual(['u1', 'u2', 'u3'])

    state.loadMore()
    expect(api.listUser).toHaveBeenCalledTimes(2)
  })

  it('resets on a filter change and ignores the response of a superseded request', () => {
    const stale = new Subject<ReturnType<typeof page>>()
    api.listUser.mockReturnValueOnce(stale).mockReturnValueOnce(of(page(['fresh'], null)))

    state.reset(null, '')
    state.loadMore() // no-op while the first load is in flight
    state.reset('ns-1', ' ali ')
    expect(api.listUser).toHaveBeenCalledTimes(2)
    expect(api.listUser).toHaveBeenLastCalledWith({ filters: { namespaceId: 'ns-1', fullText: 'ali' } })

    stale.next(page(['stale'], 'c9'))
    expect(state.users().map((u) => u.id)).toEqual(['fresh'])
    expect(state.nextCursor()).toBeNull()
  })

  it('keeps the rows and retries the same cursor after a load-more failure', () => {
    const failing = new Subject<never>()
    api.listUser
      .mockReturnValueOnce(of(page(['u1'], 'c1')))
      .mockReturnValueOnce(failing)
      .mockReturnValueOnce(of(page(['u2'], null)))
    state.reset(null, '')
    jest.spyOn(console, 'error').mockImplementation()

    state.loadMore()
    failing.error(new Error('boom'))
    expect(state.loadError()).toBe(true)
    expect(state.users()).toHaveLength(1)

    state.loadMore()
    expect(api.listUser).toHaveBeenLastCalledWith(expect.objectContaining({ next: 'c1' }))
    expect(state.users().map((u) => u.id)).toEqual(['u1', 'u2'])
    expect(state.loadError()).toBe(false)
  })

  it('retries a failed first page through loadMore and clears the error on success', () => {
    jest.spyOn(console, 'error').mockImplementation()
    api.listUser.mockReturnValueOnce(throwError(() => new Error('boom'))).mockReturnValueOnce(of(page(['u1'], null)))
    state.reset(null, '')
    expect(state.loadError()).toBe(true)

    state.loadMore()

    expect(api.listUser).toHaveBeenLastCalledWith({ filters: { namespaceId: undefined, fullText: undefined } })
    expect(state.users().map((u) => u.id)).toEqual(['u1'])
    expect(state.loadError()).toBe(false)
  })

  it('removes a deleted user at once and re-fetches the count instead of decrementing it', () => {
    api.listUser.mockReturnValue(of(page(['u1', 'u2'], null)))
    api.countUser.mockReturnValueOnce(of(count(2))).mockReturnValueOnce(of(count(7)))
    api.deleteUser.mockReturnValue(of(undefined))
    state.reset(null, '')

    state.deleteUser('u1').subscribe()

    expect(state.users().map((u) => u.id)).toEqual(['u2'])
    expect(api.countUser).toHaveBeenCalledTimes(2)
    expect(state.totalCount()).toBe(7)
  })

  it('does not count after a failed delete', () => {
    api.listUser.mockReturnValue(of(page(['u1'], null)))
    api.deleteUser.mockReturnValue(throwError(() => new Error('boom')))
    state.reset(null, '')

    state.deleteUser('u1').subscribe({ error: () => undefined })

    expect(state.users()).toHaveLength(1)
    expect(api.countUser).toHaveBeenCalledTimes(1)
  })

  it('keeps the rows while a new filtered page loads, then replaces them', () => {
    const next = new Subject<ReturnType<typeof page>>()
    api.listUser.mockReturnValueOnce(of(page(['u1', 'u2'], 'c1'))).mockReturnValueOnce(next)
    state.reset(null, '')

    state.reset(null, 'ali')

    expect(state.isFiltered()).toBe(true)
    expect(state.isLoading()).toBe(true)
    expect(state.users().map((u) => u.id)).toEqual(['u1', 'u2'])
    expect(state.nextCursor()).toBeNull()

    next.next(page(['ali'], null))
    expect(state.users().map((u) => u.id)).toEqual(['ali'])
  })

  it('empties the rows when the first page of a new filter fails', () => {
    jest.spyOn(console, 'error').mockImplementation()
    api.listUser.mockReturnValueOnce(of(page(['u1'], null))).mockReturnValueOnce(throwError(() => new Error('boom')))
    state.reset(null, '')

    state.reset(null, 'ali')

    expect(state.users()).toEqual([])
    expect(state.loadError()).toBe(true)
  })

  describe('count', () => {
    it('starts with page 1 for the same filters, never with load-more, and does not block the list', () => {
      const pending = new Subject<{ totalCount: number }>()
      api.listUser.mockReturnValueOnce(of(page(['u1'], 'c1'))).mockReturnValueOnce(of(page(['u2'], null)))
      api.countUser.mockReturnValue(pending)

      state.reset('ns-1', ' ali ')

      expect(api.countUser).toHaveBeenCalledWith({ namespaceId: 'ns-1', fullText: 'ali' })
      expect(state.users().map((u) => u.id)).toEqual(['u1'])
      expect(state.totalCount()).toBeNull()

      state.loadMore()
      expect(api.countUser).toHaveBeenCalledTimes(1)

      pending.next(count(2))
      expect(state.totalCount()).toBe(2)
    })

    it('counts again on every filter change and resets the total to unknown meanwhile', () => {
      api.listUser.mockReturnValue(of(page([], null)))
      api.countUser.mockReturnValueOnce(of(count(5)))
      state.reset(null, '')
      expect(state.totalCount()).toBe(5)

      api.countUser.mockReturnValueOnce(new Subject())
      state.reset('ns-2', '')

      expect(api.countUser).toHaveBeenLastCalledWith({ namespaceId: 'ns-2', fullText: undefined })
      expect(state.totalCount()).toBeNull()
    })

    it('drops the count of a superseded filter even when it arrives last', () => {
      const countA = new Subject<{ totalCount: number }>()
      const countB = new Subject<{ totalCount: number }>()
      api.listUser.mockReturnValue(of(page([], null)))
      api.countUser.mockReturnValueOnce(countA).mockReturnValueOnce(countB)

      state.reset(null, 'a')
      state.reset(null, 'b')
      countB.next(count(2))
      countA.next(count(99))

      expect(state.totalCount()).toBe(2)
    })

    it('leaves the rows and the error state alone, and the total unknown, when the count fails', () => {
      jest.spyOn(console, 'error').mockImplementation()
      api.listUser.mockReturnValue(of(page(['u1'], null)))
      api.countUser.mockReturnValue(throwError(() => new Error('boom')))

      state.reset(null, '')

      expect(state.users().map((u) => u.id)).toEqual(['u1'])
      expect(state.loadError()).toBe(false)
      expect(state.totalCount()).toBeNull()
    })

    it('keeps counting after a failed count', () => {
      jest.spyOn(console, 'error').mockImplementation()
      api.listUser.mockReturnValue(of(page([], null)))
      api.countUser.mockReturnValueOnce(throwError(() => new Error('boom'))).mockReturnValueOnce(of(count(4)))

      state.reset(null, '')
      state.reset(null, 'a')

      expect(state.totalCount()).toBe(4)
    })

    it('still counts when page 1 fails', () => {
      jest.spyOn(console, 'error').mockImplementation()
      api.listUser.mockReturnValue(throwError(() => new Error('boom')))
      api.countUser.mockReturnValue(of(count(3)))

      state.reset(null, '')

      expect(state.loadError()).toBe(true)
      expect(state.totalCount()).toBe(3)
    })
  })
})
