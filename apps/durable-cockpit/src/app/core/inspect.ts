import {
  DashboardInspection,
  InspectResult,
  KIND_DATADOG,
  KIND_FACTORY_RUNS,
  KIND_GITHUB_ACTIONS,
  KIND_GITHUB_ISSUES,
  KIND_JIRA,
  SourceKind,
  SourceKindInfo,
  SourceOptionInfo,
  WatchMode,
} from './models'
import { sourceKindLabel } from './labels'

/**
 * What the cockpit offers when the service does not know GET /source-kinds yet (backend not up to date), or has not
 * answered yet: every kind, so that the source type selector of the form is complete from the start.
 */
export const FALLBACK_SOURCE_KINDS: SourceKindInfo[] = [
  { kind: KIND_JIRA, profile: 'TICKET' },
  { kind: KIND_DATADOG, profile: 'LOG' },
  { kind: KIND_GITHUB_ISSUES, profile: 'ISSUE', modes: ['ALERT', 'FIX'] },
  { kind: KIND_GITHUB_ACTIONS, profile: 'RUN', modes: ['ALERT'] },
  { kind: KIND_FACTORY_RUNS, profile: 'RUN', modes: ['ALERT'] },
]

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function text(value: unknown): string | undefined {
  return typeof value === 'string' && value ? value : undefined
}

function textList(value: unknown): string[] | undefined {
  if (!Array.isArray(value)) return undefined
  const list = value.filter((v): v is string => typeof v === 'string' && v.length > 0)
  return list.length > 0 ? list : undefined
}

const MODES: WatchMode[] = ['ALERT', 'TICKET', 'FIX']

function optionFieldList(value: unknown): SourceOptionInfo[] | undefined {
  if (!Array.isArray(value)) return undefined
  const fields = value.flatMap((entry): SourceOptionInfo[] => {
    if (!isRecord(entry)) return []
    const key = text(entry['key'])
    if (!key) return []
    return [
      { key, label: text(entry['label']) ?? key, type: text(entry['type']) ?? 'string', default: entry['default'] },
    ]
  })
  return fields.length > 0 ? fields : undefined
}

function modeList(value: unknown): WatchMode[] | undefined {
  if (!Array.isArray(value)) return undefined
  const modes = value.filter((m): m is WatchMode => MODES.includes(m as WatchMode))
  return modes.length > 0 ? modes : undefined
}

/**
 * The answer of GET /source-kinds, read tolerantly: a list (or `{kinds: [...]}`) of kind names or of objects with
 * `kind` (or `id` / `name`), `profile`, `examples`, `inspectHint`, `options`, `modes` and `modesNote`. Anything unreadable falls back on
 * [FALLBACK_SOURCE_KINDS].
 */
export function normalizeSourceKinds(raw: unknown): SourceKindInfo[] {
  const list = Array.isArray(raw)
    ? raw
    : isRecord(raw) && Array.isArray(raw['kinds'])
      ? (raw['kinds'] as unknown[])
      : []
  const kinds: SourceKindInfo[] = []
  for (const entry of list) {
    if (typeof entry === 'string' && entry) {
      kinds.push({ kind: entry })
    } else if (isRecord(entry)) {
      const kind = text(entry['kind']) ?? text(entry['id']) ?? text(entry['name'])
      if (!kind) continue
      kinds.push({
        kind,
        profile: text(entry['profile']),
        label: text(entry['label']) ?? text(entry['title']),
        description: text(entry['description']),
        examples: textList(entry['examples']),
        inspectHint: text(entry['inspectHint']),
        options: isRecord(entry['options']) ? entry['options'] : undefined,
        optionFields: optionFieldList(entry['options']),
        modes: modeList(entry['modes']),
        modesNote: text(entry['modesNote']),
      })
    }
  }
  return kinds.length > 0 ? kinds : FALLBACK_SOURCE_KINDS
}

/** The generic inspect answer with every field present, even when the service leaves one out. */
export function normalizeInspect(raw: Partial<InspectResult> | null | undefined, kind?: SourceKind): InspectResult {
  return {
    origin: { ...(raw?.origin ?? {}), kind: raw?.origin?.kind ?? kind },
    sources: raw?.sources ?? [],
    ignored: raw?.ignored ?? [],
  }
}

/** The former Datadog-only inspect answer, shaped as the generic one. */
export function fromDatadogInspection(inspection: DashboardInspection): InspectResult {
  return {
    origin: { kind: KIND_DATADOG, ref: inspection.dashboardId, title: inspection.title, url: inspection.url },
    sources: inspection.sources,
    ignored: inspection.ignoredWidgets ?? [],
  }
}

// ── Detection of the type of a pasted address ──

const DATADOG_ID = /^[a-z0-9]{3}-[a-z0-9]{3}-[a-z0-9]{3}$/
const DATADOG_HOST = /(^|\.)(datadoghq\.(com|eu)|ddog-gov\.com)$/i
const JIRA_HOST = /(^|\.)(atlassian\.net|jira\.com)$/i
const JQL_CLAUSE =
  /\b(project|assignee|reporter|status|statuscategory|issuetype|type|resolution|priority|labels?|sprint|component|fixversion|key|created|updated|resolved|due|text|summary|description)\s*(!=|=|~|<=|>=|<|>|\s(?:not\s+)?in\b|\sis\b|\swas\b)/i
const JQL_ORDER = /\border\s+by\b/i
const GITHUB_HOST = /(^|\.)github\.com$/i
const GITHUB_REPO_QUALIFIER = /(^|\s)repo:[\w.-]+\/[\w.-]+/i
const GITHUB_ACTIONS_TEXT = /^actions\b|(^|\s)workflow:\S+/i
const GITHUB_ISSUE_TEXT =
  /(^|\s)(is:(issue|open|closed)|state:(open|closed)|label:|author:|assignee:|milestone:|in:(title|body|comments))/i
const GITHUB_URL_THEN_TEXT = /^https?:\/\/(www\.)?github\.com\/[\w.-]+\/[\w.-]+\s+\S/i
const FACTORY_TEXT = /^factory(\s+(runs?|workflows?|executions?))?$/i

function parseUrl(value: string): URL | null {
  if (!/^https?:\/\//i.test(value)) return null
  try {
    return new URL(value)
  } catch {
    return null
  }
}

/** What a github.com address is, as far as the path says: an issues list or search, an Actions page, or nothing we watch. */
function githubKind(url: URL): SourceKind | null {
  const segments = url.pathname.split('/').filter(Boolean)
  if (segments[0] === 'issues' && segments.length === 1) return KIND_GITHUB_ISSUES
  if (segments[0] === 'search') return url.searchParams.get('type') === 'issues' ? KIND_GITHUB_ISSUES : null
  if (segments.length >= 3 && segments[2] === 'actions') return KIND_GITHUB_ACTIONS
  if (segments.length === 3 && segments[2] === 'issues') return KIND_GITHUB_ISSUES
  return null
}

/**
 * Local guess of the type of a pasted address, used while the service has no `POST /detect` (the service stays the
 * reference): a Datadog dashboard URL or id, a GitHub issues / Actions address or search, a Jira site / filter / JQL.
 * Null when nothing is recognized.
 */
export function detectKind(input: string | null | undefined): SourceKind | null {
  const value = (input ?? '').trim()
  if (!value) return null
  if (FACTORY_TEXT.test(value)) return KIND_FACTORY_RUNS
  if (DATADOG_ID.test(value)) return KIND_DATADOG
  if (GITHUB_URL_THEN_TEXT.test(value)) return KIND_GITHUB_ISSUES
  const url = parseUrl(value)
  if (url) {
    if (GITHUB_HOST.test(url.hostname)) return githubKind(url)
    if (DATADOG_HOST.test(url.hostname) && url.pathname.includes('/dashboard/')) return KIND_DATADOG
    if (JIRA_HOST.test(url.hostname)) return KIND_JIRA
    if (url.searchParams.has('filter') || url.searchParams.has('jql')) return KIND_JIRA
    return null
  }
  if (GITHUB_REPO_QUALIFIER.test(value)) {
    if (GITHUB_ACTIONS_TEXT.test(value)) return KIND_GITHUB_ACTIONS
    if (GITHUB_ISSUE_TEXT.test(value)) return KIND_GITHUB_ISSUES
  }
  return JQL_CLAUSE.test(value) || JQL_ORDER.test(value) ? KIND_JIRA : null
}

// ── Texts of the form built from the kinds the service offers ──

/** Examples shown when the service gives none for a kind. */
const BUILT_IN_EXAMPLES: Record<string, string[]> = {
  [KIND_DATADOG]: ['https://app.datadoghq.eu/dashboard/…'],
  [KIND_JIRA]: ['https://acme.atlassian.net/issues/?filter=10042', 'project = PROJ AND type = Bug'],
  [KIND_GITHUB_ISSUES]: [
    'https://github.com/acme/app/issues?q=is%3Aopen+label%3Abug',
    'repo:acme/app is:open label:bug',
  ],
  [KIND_GITHUB_ACTIONS]: [
    'https://github.com/acme/app/actions',
    'https://github.com/acme/app/actions/workflows/ci.yml?query=branch%3Amain',
  ],
  // Nothing to paste: the Factory is the configured one.
  [KIND_FACTORY_RUNS]: [],
}

/** What can be pasted, for the sentence "Paste a Datadog dashboard, a Jira filter or a JQL". */
const BUILT_IN_NOUNS: Record<string, string[]> = {
  [KIND_DATADOG]: ['a Datadog dashboard'],
  [KIND_JIRA]: ['a Jira filter', 'a JQL'],
  [KIND_GITHUB_ISSUES]: ['a GitHub issues address or search'],
  [KIND_GITHUB_ACTIONS]: ['a GitHub Actions address'],
  [KIND_FACTORY_RUNS]: [],
}

/** What Inspect reads, per kind, when the service gives no `inspectHint`. */
const BUILT_IN_HINTS: Record<string, string> = {
  [KIND_DATADOG]: 'Each log widget of the dashboard becomes a source. Other widgets are ignored.',
  [KIND_JIRA]:
    'A filter URL gives its JQL, a board URL its project, and a JQL is taken as it is: it already carries what to watch. Nothing to inspect, just save.',
  [KIND_GITHUB_ISSUES]:
    'The unassigned issues a GitHub search matches (pull requests and assigned issues are left out). The search must name a repo: or an org:. Reported on Slack, and sent to Factory in mode Fix.',
  [KIND_GITHUB_ACTIONS]:
    'The workflow runs of a repository, optionally one workflow, branch, event or actor. A failure is reported once per attempt, on Slack only.',
  [KIND_FACTORY_RUNS]:
    'Nothing to paste: the Factory is the configured one. Every run and workflow of the Factory workstreams you may read (or of the one workstream you name) is watched, whoever launched it. A failure and a human wait that lasted 5, 10 or 15 minutes are reported on Slack; nothing is started, retried or answered.',
}

export function kindExamples(info: SourceKindInfo): string[] {
  return info.examples?.length ? info.examples : (BUILT_IN_EXAMPLES[info.kind] ?? [])
}

export function kindHint(info: SourceKindInfo | undefined): string {
  const fallback = 'Inspect reads what this address offers as sources.'
  return info?.inspectHint ?? (info ? BUILT_IN_HINTS[info.kind] : undefined) ?? fallback
}

export function kindName(info: SourceKindInfo): string {
  return info.label ?? sourceKindLabel(info.kind)
}

/** The examples of every kind, one after the other: the placeholder of the single field. */
export function inspectPlaceholder(kinds: SourceKindInfo[]): string {
  return kinds.flatMap(kindExamples).join(' · ')
}

function orList(items: string[]): string {
  return items.length <= 1 ? (items[0] ?? '') : `${items.slice(0, -1).join(', ')} or ${items[items.length - 1]}`
}

/** "Paste a Datadog dashboard, a Jira filter or a JQL: the type is detected." */
export function pasteHelp(kinds: SourceKindInfo[]): string {
  const nouns = kinds.flatMap((k) => BUILT_IN_NOUNS[k.kind] ?? [`a ${kindName(k).toLowerCase()} address`])
  return `Paste ${orList(nouns)}: the type is detected.`
}
