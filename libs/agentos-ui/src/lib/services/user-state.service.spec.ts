import { TestBed } from '@angular/core/testing'
import { PromptCacheTtl, User, UserControllerService } from '@whoz-oss/agentos-api-client'
import { of, Subject } from 'rxjs'
import { UserStateService } from './user-state.service'

describe('UserStateService.loadMe', () => {
  let controller: { getMeUser: jest.Mock }
  let pending: Subject<User>[]
  let service: UserStateService

  const me: User = {
    id: 'u-1',
    email: 'alice@example.com',
    externalId: 'alice@example.com',
    firstname: 'Alice',
    isAdmin: false,
    promptCacheTtl: PromptCacheTtl.STANDARD,
  }

  beforeEach(() => {
    pending = []
    controller = {
      // One Subject per HTTP request, so a test decides when each request answers.
      getMeUser: jest.fn().mockImplementation(() => {
        const response = new Subject<User>()
        pending.push(response)
        return response
      }),
    }
    TestBed.configureTestingModule({ providers: [{ provide: UserControllerService, useValue: controller }] })
    service = TestBed.inject(UserStateService)
  })

  function answer(index: number, user: User): void {
    pending[index].next(user)
    pending[index].complete()
  }

  it('shares a single request between callers that arrive while it is in flight', () => {
    const first: User[] = []
    const second: User[] = []

    service.loadMe().subscribe((user) => first.push(user))
    service.loadMe().subscribe((user) => second.push(user))

    expect(controller.getMeUser).toHaveBeenCalledTimes(1)
    expect(service.currentUser()).toBeNull()

    answer(0, me)

    expect(first).toEqual([me])
    expect(second).toEqual([me])
    expect(service.currentUser()).toEqual(me)
    expect(controller.getMeUser).toHaveBeenCalledTimes(1)
  })

  it('issues a new request once the previous one has completed', () => {
    service.loadMe().subscribe()
    answer(0, me)

    const refreshed: User = { ...me, firstname: 'Alicia' }
    const received: User[] = []
    service.loadMe().subscribe((user) => received.push(user))

    expect(controller.getMeUser).toHaveBeenCalledTimes(2)
    answer(1, refreshed)
    expect(received).toEqual([refreshed])
    expect(service.currentUser()?.firstname).toBe('Alicia')
  })

  it('passes a failure to every waiting caller, then lets the next call retry', () => {
    const errors: unknown[] = []
    const failure = new Error('boom')
    service.loadMe().subscribe({ error: (err) => errors.push(err) })
    service.loadMe().subscribe({ error: (err) => errors.push(err) })
    expect(controller.getMeUser).toHaveBeenCalledTimes(1)

    pending[0].error(failure)

    expect(errors).toEqual([failure, failure])
    expect(service.currentUser()).toBeNull()

    service.loadMe().subscribe()
    expect(controller.getMeUser).toHaveBeenCalledTimes(2)
    answer(1, me)
    expect(service.currentUser()).toEqual(me)
  })
})

describe('UserStateService.updateMe', () => {
  let controller: { getMeUser: jest.Mock; updateUser: jest.Mock }
  let service: UserStateService

  const me: User = {
    id: 'u-1',
    email: 'alice@example.com',
    externalId: 'alice@example.com',
    firstname: 'Alice',
    isAdmin: false,
    promptCacheTtl: PromptCacheTtl.STANDARD,
  }

  beforeEach(() => {
    controller = {
      getMeUser: jest.fn().mockReturnValue(of(me)),
      updateUser: jest.fn().mockImplementation((_id: string, user: User) => of(user)),
    }
    TestBed.configureTestingModule({ providers: [{ provide: UserControllerService, useValue: controller }] })
    service = TestBed.inject(UserStateService)
    service.loadMe().subscribe()
  })

  it('sends the full user with the chosen prompt cache and stores the result', () => {
    service
      .updateMe({
        firstname: 'Alice',
        lastname: undefined,
        bio: undefined,
        preferredLanguage: undefined,
        promptCacheTtl: PromptCacheTtl.EXTENDED,
      })
      .subscribe()

    expect(controller.updateUser).toHaveBeenCalledWith('u-1', { ...me, promptCacheTtl: PromptCacheTtl.EXTENDED })
    expect(service.currentUser()?.promptCacheTtl).toBe(PromptCacheTtl.EXTENDED)
  })

  it('throws when the current user is not loaded', () => {
    service.currentUser.set(null)

    expect(() =>
      service.updateMe({
        firstname: undefined,
        lastname: undefined,
        bio: undefined,
        preferredLanguage: undefined,
        promptCacheTtl: PromptCacheTtl.EXTENDED,
      })
    ).toThrow('Cannot update: current user not loaded')
  })
})
