import { AdminCaseListing, Case, NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import {
  caseListingFor,
  forcedListModeFor,
  isSectionExpanded,
  MIN_SEARCH_LENGTH,
  searchQueryOf,
  sectionMatches,
} from './namespace-sections'

const ns = (id: string, name: string, extra: Partial<NamespaceListItem> = {}): NamespaceListItem => ({
  id,
  name,
  role: NamespaceListItemRoleEnum.MEMBER,
  favorite: false,
  personal: false,
  ...extra,
})

const caseWith = (id: string, extra: Partial<Case> = {}): Case =>
  ({ id, namespaceId: 'ns', ...extra }) as unknown as Case

describe('isSectionExpanded', () => {
  it('expands the personal, the starred and the active namespaces by default, and collapses the others', () => {
    expect(isSectionExpanded(ns('me', 'Me', { personal: true }), null, {})).toBe(true)
    expect(isSectionExpanded(ns('s', 'Starred', { favorite: true }), null, {})).toBe(true)
    expect(isSectionExpanded(ns('a', 'Alpha'), 'a', {})).toBe(true)
    expect(isSectionExpanded(ns('o', 'Other'), 'a', {})).toBe(false)
  })

  it('lets an explicit choice win over the default', () => {
    expect(isSectionExpanded(ns('s', 'Starred', { favorite: true }), null, { s: false })).toBe(false)
    expect(isSectionExpanded(ns('o', 'Other'), null, { o: true })).toBe(true)
  })

  it('lets an explicit choice collapse the active namespace, the personal one included', () => {
    expect(isSectionExpanded(ns('a', 'Alpha'), 'a', { a: false })).toBe(false)
    expect(isSectionExpanded(ns('me', 'Me', { personal: true }), 'me', { me: false })).toBe(false)
    expect(isSectionExpanded(ns('a', 'Alpha'), 'a', { a: true })).toBe(true)
  })
})

describe('caseListingFor', () => {
  const R = NamespaceListItemRoleEnum
  const L = AdminCaseListing

  it.each([R.ADMIN, R.SUPER_ADMIN])('gives the effective listing to an administrator (%s)', (role) => {
    expect(caseListingFor(ns('a', 'A', { role, adminCaseListingEffective: L.SWITCH }))).toBe(L.SWITCH)
    expect(caseListingFor(ns('a', 'A', { role, adminCaseListingEffective: L.ALL }))).toBe(L.ALL)
  })

  it('gives OWN to an administrator of a server that sends no value', () => {
    expect(caseListingFor(ns('a', 'A', { role: R.ADMIN }))).toBe(L.OWN)
  })

  it.each([L.OWN, L.SWITCH, L.ALL])('gives OWN to a member whatever the setting (%s)', (listing) => {
    expect(caseListingFor(ns('a', 'A', { role: R.MEMBER, adminCaseListingEffective: listing }))).toBe(L.OWN)
  })

  it('gives OWN when there is no namespace', () => {
    expect(caseListingFor(undefined)).toBe(L.OWN)
    expect(caseListingFor(null)).toBe(L.OWN)
  })
})

describe('forcedListModeFor', () => {
  it('forces mine for OWN, all for ALL, and leaves SWITCH to the caller', () => {
    expect(forcedListModeFor(AdminCaseListing.OWN)).toBe('mine')
    expect(forcedListModeFor(AdminCaseListing.ALL)).toBe('all')
    expect(forcedListModeFor(AdminCaseListing.SWITCH)).toBeNull()
  })
})

describe('searchQueryOf', () => {
  it('is the trimmed text once it is long enough', () => {
    expect(searchQueryOf('  plan ')).toBe('plan')
    expect(searchQueryOf('ab')).toBe('ab')
  })

  it('is nothing for a single letter, which would match nearly everything, or for blanks', () => {
    expect(MIN_SEARCH_LENGTH).toBe(2)
    expect(searchQueryOf('a')).toBe('')
    expect(searchQueryOf(' a ')).toBe('')
    expect(searchQueryOf('   ')).toBe('')
    expect(searchQueryOf('')).toBe('')
  })
})

describe('sectionMatches', () => {
  it('matches everything without a query', () => {
    expect(sectionMatches(ns('a', 'Alpha'), null, '')).toBe(true)
    expect(sectionMatches(ns('a', 'Alpha'), [], '   ')).toBe(true)
  })

  it('matches by namespace name, case-insensitively, even when its cases are not loaded', () => {
    expect(sectionMatches(ns('a', 'whoz-sprint'), null, 'SPRINT')).toBe(true)
    expect(sectionMatches(ns('a', 'whoz-sprint'), null, 'core')).toBe(false)
  })

  it('matches by the title, the id or the summary of a loaded case', () => {
    const cases = [
      caseWith('c-1', { title: 'Fix the login' }),
      caseWith('c-2', { title: 'Other', summary: 'about invoices' }),
    ]
    const namespace = ns('a', 'Alpha')

    expect(sectionMatches(namespace, cases, 'login')).toBe(true)
    expect(sectionMatches(namespace, cases, 'invoice')).toBe(true)
    expect(sectionMatches(namespace, cases, 'c-2')).toBe(true)
    expect(sectionMatches(namespace, cases, 'nothing')).toBe(false)
  })

  it('does not match when no case is loaded and the name does not match', () => {
    expect(sectionMatches(ns('a', 'Alpha'), [], 'login')).toBe(false)
    expect(sectionMatches(ns('a', 'Alpha'), null, 'login')).toBe(false)
  })
})
