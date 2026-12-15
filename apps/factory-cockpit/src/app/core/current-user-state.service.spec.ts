import { TestBed } from '@angular/core/testing'
import { throwError, of } from 'rxjs'
import { AgentOsApiService, CurrentUser } from './agentos-api.service'
import { CurrentUserState } from './current-user-state.service'

jest.mock('./gravatar', () => ({ gravatarUrl: jest.fn().mockResolvedValue(null) }))

function createState(getMe: jest.Mock): CurrentUserState {
  TestBed.configureTestingModule({ providers: [{ provide: AgentOsApiService, useValue: { getMe } }] })
  return TestBed.inject(CurrentUserState)
}

function loaded(user: CurrentUser): CurrentUserState {
  const state = createState(jest.fn().mockReturnValue(of(user)))
  state.load()
  return state
}

describe('CurrentUserState', () => {
  it('derives the full name, first name and initials from the user', () => {
    const state = loaded({ firstname: ' ada ', lastname: 'Lovelace', email: 'ada@example.com' })
    expect(state.status()).toBe('ready')
    expect(state.fullName()).toBe('ada Lovelace')
    expect(state.firstName()).toBe('ada')
    expect(state.initials()).toBe('AL')
    expect(state.hasIdentity()).toBe(true)
  })

  it('falls back to the email for a user without a name', () => {
    const state = loaded({ firstname: null, lastname: '', email: 'ada@example.com' })
    expect(state.fullName()).toBe('')
    expect(state.initials()).toBe('A')
    expect(state.hasIdentity()).toBe(true)
  })

  it('has no identity for a user without any usable data', () => {
    const state = loaded({ id: 'u-1', firstname: ' ', lastname: null, email: null })
    expect(state.initials()).toBe('')
    expect(state.hasIdentity()).toBe(false)
  })

  it('has no identity and no error thrown when the request fails', () => {
    const state = createState(jest.fn().mockReturnValue(throwError(() => ({ status: 500 }))))
    state.load()
    expect(state.status()).toBe('error')
    expect(state.currentUser()).toBeNull()
    expect(state.hasIdentity()).toBe(false)
  })

  it('loads only once', () => {
    const getMe = jest.fn().mockReturnValue(of({ email: 'ada@example.com' }))
    const state = createState(getMe)
    state.load()
    state.load()
    expect(getMe).toHaveBeenCalledTimes(1)
  })
})
