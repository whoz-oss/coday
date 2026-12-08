import { PRIMARY_OUTLET, UrlTree } from '@angular/router'
import { CaseStatusEnum } from '@whoz-oss/agentos-api-client'
import type { CaseTitle } from './case-title-state.service'

export type PageSection = 'case' | 'namespaceSettings' | 'admin' | 'profile' | 'none'

/** Where the user is, derived from the URL only. */
export interface PageContext {
  readonly section: PageSection
  readonly namespaceId: string | null
  readonly caseId: string | null
}

/** What the title shows, once names and status are resolved. */
export interface PageTitleInput {
  readonly section: PageSection
  /** Display name of the namespace; null when unknown (segment dropped). */
  readonly namespaceName: string | null
  /** The open case; null when no case is open (namespace home). Only read for section 'case'. */
  readonly caseTitle: CaseTitle | null
  /** True when the open case is listed without a title yet. Wins over caseTitle. */
  readonly untitled: boolean
  /** Status of the open case; null when unknown. */
  readonly status: CaseStatusEnum | string | null
  /** True when the case finished while the tab was hidden (the 🔵 flag). */
  readonly attention: boolean
}

export const APP_TITLE = 'Coday'
export const TITLE_SEPARATOR = ' – '
export const CASE_TITLE_MAX_LENGTH = 50

const NO_CONTEXT: PageContext = { section: 'none', namespaceId: null, caseId: null }

/** First path segments that are not a namespace: they never lead to the namespace settings. */
const NON_TABLE_ROOTS = new Set(['namespaces', 'oauth', 'welcome', 'notifications'])

function queryParam(url: UrlTree, name: string): string | null {
  const value = url.queryParams[name]
  return typeof value === 'string' && value.length > 0 ? value : null
}

/** Where the user is, from the URL alone: the section, and the namespace and case ids it carries, if any. */
export function pageContextOf(url: UrlTree): PageContext {
  const paths = (url.root.children[PRIMARY_OUTLET]?.segments ?? []).map((segment) => segment.path)
  // Defensive: the legacy `/agentos/...` prefix is stripped by a redirect before NavigationEnd.
  if (paths[0] === 'agentos') paths.shift()
  const first = paths[0]
  if (!first) return NO_CONTEXT

  if (first === 'home') {
    // `parentCase` (composer of a sub-case) is deliberately ignored: it is the namespace home.
    return { section: 'case', namespaceId: queryParam(url, 'ns'), caseId: queryParam(url, 'case') }
  }
  if (first === 'admin') return { section: 'admin', namespaceId: null, caseId: null }
  if (first === 'me' || first === 'user') return { section: 'profile', namespaceId: null, caseId: null }
  if (NON_TABLE_ROOTS.has(first)) return NO_CONTEXT
  return { section: 'namespaceSettings', namespaceId: first, caseId: null }
}

/** A case title as the tab shows it: at most 50 characters, cut with an ellipsis. */
export function truncateCaseTitle(title: string): string {
  const trimmed = title.trim()
  if (trimmed.length <= CASE_TITLE_MAX_LENGTH) return trimmed
  return trimmed.slice(0, CASE_TITLE_MAX_LENGTH - 1).trimEnd() + '…'
}

/**
 * The single table of status emojis. `IDLE` only has one (🔵) when the case finished while the tab was hidden;
 * `CREATED`, an unknown status and no status have none.
 */
export function statusEmojiOf(status: string | null, attention: boolean): string | null {
  switch (status) {
    case CaseStatusEnum.RUNNING:
      return '⏳'
    case CaseStatusEnum.PENDING:
      return '🕓'
    case CaseStatusEnum.ERROR:
      return '❌'
    case CaseStatusEnum.KILLED:
      return '\u23F9\uFE0F'
    case CaseStatusEnum.IDLE:
      return attention ? '🔵' : null
    default:
      return null
  }
}

/** The tab title, from the most specific part to the most general one. */
export function composePageTitle(input: PageTitleInput): string {
  const namespace = input.namespaceName?.trim() || null
  const parts: (string | null)[] = []

  switch (input.section) {
    case 'admin':
      parts.push('Administration')
      break
    case 'profile':
      parts.push('Profile')
      break
    case 'namespaceSettings':
      parts.push('Settings', namespace)
      break
    case 'case':
      parts.push(caseSegment(input), namespace)
      break
    case 'none':
      break
  }
  parts.push(APP_TITLE)
  return parts.filter((part): part is string => !!part).join(TITLE_SEPARATOR)
}

/** The case part of a case page title; null on the namespace home and when the title is not readable. */
function caseSegment(input: PageTitleInput): string | null {
  if (input.untitled) return 'New case'
  if (input.caseTitle?.state !== 'known') return null
  const title = truncateCaseTitle(input.caseTitle.title)
  if (!title) return null
  const emoji = statusEmojiOf(input.status, input.attention)
  return emoji ? `${emoji} ${title}` : title
}
