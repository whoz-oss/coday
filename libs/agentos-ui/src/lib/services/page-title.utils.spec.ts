import { Router } from '@angular/router'
import { TestBed } from '@angular/core/testing'
import { CaseStatusEnum } from '@whoz-oss/agentos-api-client'
import { CaseTitle } from './case-title-state.service'
import { composePageTitle, PageTitleInput, pageContextOf, statusEmojiOf, truncateCaseTitle } from './page-title.utils'

const known = (title: string): CaseTitle => ({ state: 'known', title })

function input(overrides: Partial<PageTitleInput> = {}): PageTitleInput {
  return {
    section: 'case',
    namespaceName: 'Alpha',
    caseTitle: known('Billing'),
    untitled: false,
    status: null,
    attention: false,
    ...overrides,
  }
}

describe('composePageTitle', () => {
  it('case open: status emoji, case title, namespace, app', () => {
    expect(composePageTitle(input({ status: CaseStatusEnum.RUNNING }))).toBe('⏳ Billing – Alpha – Coday')
  })

  it('case open without status emoji: no prefix', () => {
    expect(composePageTitle(input({ status: CaseStatusEnum.IDLE }))).toBe('Billing – Alpha – Coday')
  })

  it('case without a generated title yet: New case', () => {
    expect(composePageTitle(input({ untitled: true, caseTitle: { state: 'unavailable' } }))).toBe(
      'New case – Alpha – Coday'
    )
  })

  it('namespace home: no case open', () => {
    expect(composePageTitle(input({ caseTitle: null }))).toBe('Alpha – Coday')
  })

  it('namespace settings', () => {
    expect(composePageTitle(input({ section: 'namespaceSettings', caseTitle: null }))).toBe('Settings – Alpha – Coday')
  })

  it('administration', () => {
    expect(composePageTitle(input({ section: 'admin', namespaceName: null, caseTitle: null }))).toBe(
      'Administration – Coday'
    )
  })

  it('profile', () => {
    expect(composePageTitle(input({ section: 'profile', namespaceName: null, caseTitle: null }))).toBe(
      'Profile – Coday'
    )
  })

  it('welcome / boot / unlisted routes', () => {
    expect(composePageTitle(input({ section: 'none', namespaceName: null, caseTitle: null }))).toBe('Coday')
  })

  it('pending case title: the case segment is dropped, without emoji nor id', () => {
    expect(composePageTitle(input({ caseTitle: { state: 'pending' }, status: CaseStatusEnum.RUNNING }))).toBe(
      'Alpha – Coday'
    )
  })

  it('unavailable case title: the case segment is dropped, without emoji nor id', () => {
    expect(composePageTitle(input({ caseTitle: { state: 'unavailable' }, status: CaseStatusEnum.ERROR }))).toBe(
      'Alpha – Coday'
    )
  })

  it('unknown namespace name: the segment is dropped', () => {
    expect(composePageTitle(input({ section: 'namespaceSettings', namespaceName: null, caseTitle: null }))).toBe(
      'Settings – Coday'
    )
    expect(composePageTitle(input({ untitled: true, namespaceName: null }))).toBe('New case – Coday')
    expect(composePageTitle(input({ namespaceName: '  ' }))).toBe('Billing – Coday')
  })

  it('truncates a long case title', () => {
    const title = composePageTitle(input({ caseTitle: known('x'.repeat(80)) }))

    expect(title).toBe(`${'x'.repeat(49)}… – Alpha – Coday`)
  })
})

describe('statusEmojiOf', () => {
  it.each([
    [CaseStatusEnum.RUNNING, false, '⏳'],
    [CaseStatusEnum.PENDING, false, '🕓'],
    [CaseStatusEnum.IDLE, true, '🔵'],
    [CaseStatusEnum.IDLE, false, null],
    [CaseStatusEnum.ERROR, false, '❌'],
    [CaseStatusEnum.ERROR, true, '❌'],
    [CaseStatusEnum.KILLED, false, '\u23F9\uFE0F'],
    [CaseStatusEnum.CREATED, false, null],
    [CaseStatusEnum.CREATED, true, null],
    [null, false, null],
    ['SOMETHING_NEW', true, null],
  ])('%s (attention %s) -> %s', (status, attention, expected) => {
    expect(statusEmojiOf(status, attention)).toBe(expected)
  })
})

describe('truncateCaseTitle', () => {
  it('keeps a title of 50 characters as is', () => {
    const title = 'y'.repeat(50)

    expect(truncateCaseTitle(title)).toBe(title)
  })

  it('cuts a title of 51 characters to 49 characters and an ellipsis', () => {
    const cut = truncateCaseTitle('y'.repeat(51))

    expect(cut).toBe(`${'y'.repeat(49)}…`)
    expect(cut).toHaveLength(50)
  })

  it('removes the white space left before the ellipsis', () => {
    expect(truncateCaseTitle(`${'z'.repeat(48)}   ${'w'.repeat(10)}`)).toBe(`${'z'.repeat(48)}…`)
  })

  it('trims the title', () => {
    expect(truncateCaseTitle('  Billing  ')).toBe('Billing')
  })
})

describe('pageContextOf', () => {
  let router: Router

  beforeEach(() => {
    TestBed.configureTestingModule({})
    router = TestBed.inject(Router)
  })

  afterEach(() => TestBed.resetTestingModule())

  const contextOf = (url: string) => pageContextOf(router.parseUrl(url))

  it('reads the namespace and the case of the case shell', () => {
    expect(contextOf('/home?ns=a&case=c')).toEqual({ section: 'case', namespaceId: 'a', caseId: 'c' })
  })

  it('is the namespace home without a case', () => {
    expect(contextOf('/home?ns=a')).toEqual({ section: 'case', namespaceId: 'a', caseId: null })
  })

  it('ignores the parent case of a sub-case composer', () => {
    expect(contextOf('/home?ns=a&parentCase=p')).toEqual({ section: 'case', namespaceId: 'a', caseId: null })
  })

  it('knows the administration', () => {
    expect(contextOf('/admin/users')).toEqual({ section: 'admin', namespaceId: null, caseId: null })
  })

  it('knows the profile', () => {
    expect(contextOf('/me')).toEqual({ section: 'profile', namespaceId: null, caseId: null })
    expect(contextOf('/user')).toEqual({ section: 'profile', namespaceId: null, caseId: null })
  })

  it('knows the namespace settings, whatever the page', () => {
    expect(contextOf('/a/edit')).toEqual({ section: 'namespaceSettings', namespaceId: 'a', caseId: null })
    expect(contextOf('/a/skills/x/edit')).toEqual({ section: 'namespaceSettings', namespaceId: 'a', caseId: null })
  })

  it.each(['/namespaces', '/namespaces/new', '/welcome', '/oauth/callback', '/notifications', '/'])(
    '%s has no title context',
    (url) => {
      expect(contextOf(url)).toEqual({ section: 'none', namespaceId: null, caseId: null })
    }
  )

  it('strips the legacy /agentos prefix', () => {
    expect(contextOf('/agentos/home?ns=a')).toEqual({ section: 'case', namespaceId: 'a', caseId: null })
  })
})
