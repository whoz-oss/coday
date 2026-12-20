import {
  DiagnosisClass,
  DiagnosisPhase,
  FailureDiagnosis,
  Incident,
  ItemSequencing,
  KIND_DATADOG,
  KIND_FACTORY_RUNS,
  KIND_JIRA,
  LogSample,
  SourceKind,
  TicketPhase,
  Watch,
  WatchOrigin,
  WatchSource,
} from './models'

/**
 * Tolerant readers of the documents durable-service sends. The backend is being generalised (sources of several
 * kinds, `WorkItem` instead of log-only incidents): every new field may be absent, and an older document only has
 * the log-shaped ones. Nothing here throws on a missing field.
 */

/** The origin of a watch, from `origin` (generic backend) or the former `dashboard` field. */
export function watchOrigin(watch: Watch): WatchOrigin {
  const legacy = watch.dashboard
  const origin = watch.origin
  return {
    kind: origin?.kind ?? watch.sources[0]?.kind ?? KIND_DATADOG,
    ref: origin?.ref ?? legacy?.dashboardId,
    title: origin?.title ?? legacy?.title,
    url: origin?.url ?? legacy?.url,
  }
}

export function watchKind(watch: Watch): SourceKind {
  return watchOrigin(watch).kind ?? KIND_DATADOG
}

/** Title shown for what the watch reads: the dashboard / filter title, else its id, else the watch name. */
export function watchOriginTitle(watch: Watch): string {
  const origin = watchOrigin(watch)
  return origin.title || origin.ref || watch.name
}

export function sourceKindOf(source: WatchSource): SourceKind {
  return source.kind ?? KIND_DATADOG
}

export function sourceOnlyMine(source: WatchSource): boolean {
  return source.config?.['onlyMine'] === true
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function isHttpUrl(value: unknown): value is string {
  return typeof value === 'string' && /^https?:\/\//.test(value)
}

function attribute(item: Incident, key: string): string | undefined {
  const value = item.attributes?.[key]
  if (typeof value === 'string') return value || undefined
  if (typeof value === 'number' || typeof value === 'boolean') return String(value)
  return undefined
}

export function itemKind(item: Incident): SourceKind {
  return item.sourceKind ?? KIND_DATADOG
}

export function itemService(item: Incident): string | undefined {
  return item.service || attribute(item, 'service')
}

export function itemErrorType(item: Incident): string | undefined {
  return item.errorType || attribute(item, 'errorType')
}

export function itemPattern(item: Incident): string | undefined {
  return item.pattern || attribute(item, 'pattern')
}

/** Evidence of the item: `evidence` (generic) falling back on `samples` (log-shaped). */
export function itemSamples(item: Incident): LogSample[] {
  return item.evidence?.length ? item.evidence : (item.samples ?? [])
}

/** First line of an item: its title, else its error type. */
export function itemHeadline(item: Incident): string | undefined {
  return item.title || itemErrorType(item) || undefined
}

/** The log pattern, when it says more than the headline. */
export function itemDetail(item: Incident): string | undefined {
  const pattern = itemPattern(item)
  return pattern && pattern !== itemHeadline(item) ? pattern : undefined
}

/** A name for the item wherever a single line is needed (page title). */
export function itemTitle(item: Incident): string {
  const typed = [itemErrorType(item), itemService(item)].filter((part): part is string => !!part).join(' · ')
  return item.title || typed || itemPattern(item) || item.externalKey || item.jiraKey || 'Finding'
}

/** The Jira ticket of the item: the one created for it, or, for a Jira source, the ticket itself. */
export function itemTicketKey(item: Incident): string | undefined {
  return item.jiraKey || (itemKind(item) === KIND_JIRA ? item.externalKey : undefined) || undefined
}

/**
 * The status of the item in its source system (Jira status of a ticket, GitHub state of an issue, level of a log line...),
 * as the source reported it at the last sweep. Not to be mixed with the status of the item inside the watch (`item.status`).
 */
export function itemSourceStatus(item: Incident): string | undefined {
  return (
    attribute(item, 'status') ||
    attribute(item, 'jira_status') ||
    attribute(item, 'state') ||
    itemSamples(item)[0]?.status ||
    undefined
  )
}

/** Notes of the history that explain a watch status (why it left the source, why it is not a bug, what it waits for...). */
const USEFUL_NOTE = /^(left the source|not a bug|incomplete|waiting for|baseline|readiness)/i

/**
 * The reason of the current watch status: the latest history note, when it says something a status alone does not
 * (the item left the source, is not a bug, is incomplete, waits for something, or was muted / put in baseline).
 */
export function itemStatusNote(item: Incident): string | undefined {
  const note = item.history?.[item.history.length - 1]?.note?.trim()
  if (!note) return undefined
  return item.status === 'MUTED' || item.status === 'BASELINE' || USEFUL_NOTE.test(note) ? note : undefined
}

/** What JEV found missing in a ticket (ids or descriptions of criteria), as the sweep stored it; empty when nothing is missing or unknown. */
export function itemReadinessMissing(item: Incident): string[] {
  const missing = item.attributes?.['readinessMissing']
  if (!Array.isArray(missing)) return []
  return missing
    .filter((m): m is string => typeof m === 'string')
    .map((m) => m.trim())
    .filter((m) => m.length > 0)
}

/** The last readiness verdict of a ticket (READY, INCOMPLETE, NOT_A_BUG): the stored attribute, else the latest `readiness` verdict of the judge. */
export function itemReadinessVerdict(item: Incident): string | undefined {
  const stored = attribute(item, 'readinessVerdict')
  if (stored) return stored
  const verdicts = item.verdicts ?? []
  for (let index = verdicts.length - 1; index >= 0; index--) {
    const verdict = verdicts[index]
    if (verdict?.command === 'readiness' && verdict.value) return verdict.value
  }
  return undefined
}

/** Why the judge reached its readiness verdict, when it said. */
export function itemReadinessReason(item: Incident): string | undefined {
  return attribute(item, 'readinessReason')
}

/** Who a GitHub issue is assigned to, as the source said at the last read; undefined when nobody is (or the item has no assignee). */
export function itemAssignee(item: Incident): string | undefined {
  return attribute(item, 'assignee')
}

/** The key of the item in its own system (TestRail case, supervised workflow...) when it is not the Jira ticket. */
export function itemOtherKey(item: Incident): string | undefined {
  return item.externalKey && item.externalKey !== itemTicketKey(item) ? item.externalKey : undefined
}

/** Bookkeeping of the readiness analysis (hashes of the ticket text): meaningless to a reader. */
const INTERNAL_ATTRIBUTES = [
  'contentHash',
  'readinessHash',
  'commentedHash',
  'notifiedHash',
  'assignmentHold',
  'failureDiagnosis',
  'sequencing',
  'feedback',
  'feedbackRouting',
]

const PHASES: DiagnosisPhase[] = ['QUEUED', 'STARTING', 'ANALYSING', 'DIAGNOSED', 'UNAVAILABLE']
const CLASSES: DiagnosisClass[] = ['TECHNICAL', 'NON_TECHNICAL', 'UNCERTAIN']
const TICKETS: TicketPhase[] = ['NONE', 'PENDING', 'UNCERTAIN', 'CREATED', 'FAILED']

function text(value: unknown): string | undefined {
  return typeof value === 'string' && value ? value : undefined
}

function textList(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((v): v is string => typeof v === 'string' && v.length > 0) : []
}

/** The triage of a Slack feedback message (`attributes.feedback`): what the judge says it is, and what the rules would do with it. */
export interface FeedbackTriage {
  classification: 'BUG' | 'EVOLUTION' | 'QUESTION' | 'NOISE'
  confidence: 'HIGH' | 'MEDIUM' | 'LOW'
  probability?: number
  decision: 'MUTE' | 'ANSWER' | 'TICKET' | 'TICKET_DOUBTFUL'
  at?: string
  /** Set by a triager's reaction on the message: their class wins over the judge's for good. */
  byTriager: boolean
  /** What the judge had said, when a triager set the class (equal to it for a confirmation). */
  judgeClassification?: FeedbackTriage['classification']
  /** Slack id of the triager. */
  correctedBy?: string
  correctedAt?: string
  /** The correction came after the message was handed over: nothing was changed, the ticket is to check by hand. */
  correctedLate: boolean
}

const FEEDBACK_CLASSES = ['BUG', 'EVOLUTION', 'QUESTION', 'NOISE'] as const
const FEEDBACK_CONFIDENCES = ['HIGH', 'MEDIUM', 'LOW'] as const
const FEEDBACK_DECISIONS = ['MUTE', 'ANSWER', 'TICKET', 'TICKET_DOUBTFUL'] as const

const FEEDBACK_CLASS_LABELS: Record<FeedbackTriage['classification'], string> = {
  BUG: 'Bug',
  EVOLUTION: 'Evolution',
  QUESTION: 'Question',
  NOISE: 'Noise',
}

/** What the rules decided; who does it (the architect, the Factory analysis run) and whether it is done is the routing's. */
const FEEDBACK_DECISION_LABELS: Record<FeedbackTriage['decision'], string> = {
  MUTE: 'Ignored, no answer',
  ANSWER: 'Answer the author, no ticket',
  TICKET: 'Find or create its ticket, answer the author with it',
  TICKET_DOUBTFUL: 'Find or create its ticket, the sorting being checked first (doubtful)',
}

/** The triage of a feedback item, read defensively; undefined while the judge has not answered (or for another kind). */
export function itemFeedback(item: Incident): FeedbackTriage | undefined {
  const raw = item.attributes?.['feedback']
  if (!raw || typeof raw !== 'object') return undefined
  const r = raw as Record<string, unknown>
  const classification = FEEDBACK_CLASSES.find((c) => c === r['classification'])
  const confidence = FEEDBACK_CONFIDENCES.find((c) => c === r['confidence'])
  const decision = FEEDBACK_DECISIONS.find((d) => d === r['decision'])
  if (!classification || !confidence || !decision) return undefined
  const probability = typeof r['probability'] === 'number' ? r['probability'] : undefined
  return {
    classification,
    confidence,
    decision,
    probability,
    at: text(r['at']),
    byTriager: r['classifiedBy'] === 'HUMAN',
    judgeClassification: FEEDBACK_CLASSES.find((c) => c === r['judgeClassification']),
    correctedBy: text(r['correctedBy']),
    correctedAt: text(r['correctedAt']),
    correctedLate: r['correctedLate'] === true,
  }
}

/** Where the routing of a feedback message stands (`attributes.feedbackRouting`), as the service stored it. */
export interface FeedbackRoutingView {
  task: 'EVOLUTION' | 'QUESTION' | 'BUG'
  phase:
    | 'QUEUED'
    | 'ASKED'
    | 'ANSWERED'
    | 'REPLIED'
    | 'SIMULATED'
    | 'WAITING_FACTORY'
    | 'WAITING_AUTHOR'
    | 'UNAVAILABLE'
  agent?: string
  outcome?: string
  ticket?: string
  reply?: string
  replyUncertain: boolean
  preview?: string
  /** The Factory run a bug report started, and its last known status. */
  workflowId?: string
  workflowStatus?: string
  /** The one question asked to the author in the thread, and what came back. */
  question?: string
  questionUncertain: boolean
  authorAnswer?: string
  authorSilent: boolean
  /** When durable put its acknowledgement reaction on the message. */
  ackAt?: string
  /** How many of the author's additions the architect or the run got. */
  additionsSent: number
  unavailableReason?: string
  lastError?: string
}

const ROUTE_PHASES = [
  'QUEUED',
  'ASKED',
  'ANSWERED',
  'REPLIED',
  'SIMULATED',
  'WAITING_FACTORY',
  'WAITING_AUTHOR',
  'UNAVAILABLE',
] as const
const ROUTE_TASKS = ['EVOLUTION', 'QUESTION', 'BUG'] as const

const ROUTE_PHASE_LABELS: Record<FeedbackRoutingView['phase'], string> = {
  QUEUED: 'Waiting to be handed over',
  ASKED: 'With the architect',
  ANSWERED: 'Answer ready, not posted yet',
  REPLIED: 'Author answered in the thread',
  SIMULATED: 'Simulated: nothing was sent',
  WAITING_FACTORY: 'With the Factory bug-analysis run',
  WAITING_AUTHOR: "Waiting for the author's answer",
  UNAVAILABLE: 'Not routed',
}

/** The routing of a feedback item, read defensively; undefined while nothing was routed. */
export function itemFeedbackRouting(item: Incident): FeedbackRoutingView | undefined {
  const raw = item.attributes?.['feedbackRouting']
  if (!raw || typeof raw !== 'object') return undefined
  const r = raw as Record<string, unknown>
  const phase = ROUTE_PHASES.find((p) => p === r['phase'])
  const task = ROUTE_TASKS.find((t) => t === r['task'])
  if (!phase || !task) return undefined
  return {
    task,
    phase,
    agent: text(r['agent']),
    outcome: text(r['outcome']),
    ticket: text(r['ticket']),
    reply: text(r['reply']),
    replyUncertain: r['replyUncertain'] === true,
    preview: text(r['preview']),
    workflowId: text(r['workflowId']),
    workflowStatus: text(r['workflowStatus']),
    question: text(r['question']),
    questionUncertain: r['questionUncertain'] === true,
    authorAnswer: text(r['authorAnswer']),
    authorSilent: r['authorSilent'] === true,
    ackAt: text(r['ackAt']),
    additionsSent: typeof r['additionsSent'] === 'number' ? r['additionsSent'] : 0,
    unavailableReason: text(r['unavailableReason']),
    lastError: text(r['lastError']),
  }
}

/** What the author added after posting (`attributes.feedbackAdditions`): an edit of the message, or their replies in its thread. */
export interface FeedbackAddition {
  kind: 'EDIT' | 'REPLY'
  text: string
  at?: string
}

export function itemFeedbackAdditions(item: Incident): FeedbackAddition[] {
  const raw = item.attributes?.['feedbackAdditions']
  if (!raw || typeof raw !== 'object') return []
  const entries = (raw as Record<string, unknown>)['entries']
  if (!Array.isArray(entries)) return []
  return entries.flatMap((e) => {
    if (!e || typeof e !== 'object') return []
    const r = e as Record<string, unknown>
    const kind = r['kind'] === 'EDIT' || r['kind'] === 'REPLY' ? r['kind'] : undefined
    const body = text(r['text'])
    return kind && body ? [{ kind, text: body, at: text(r['at']) }] : []
  })
}

export function routePhaseLabel(phase: FeedbackRoutingView['phase']): string {
  return ROUTE_PHASE_LABELS[phase]
}

/** "Bug · high confidence" */
export function feedbackClassLabel(triage: FeedbackTriage): string {
  if (triage.byTriager) return `${FEEDBACK_CLASS_LABELS[triage.classification]} · set by a sorter`
  return `${FEEDBACK_CLASS_LABELS[triage.classification]} · ${triage.confidence.toLowerCase()} confidence`
}

/** One line of the triage quality tables: what was checked, and the share the judge had right ('—' while nothing is checked). */
export function qualityShare(checked: number, agreed: number): string {
  return checked === 0 ? '—' : `${Math.round((agreed * 100) / checked)} %`
}

/** "Bug", the name of a class. */
export function feedbackClassName(classification: FeedbackTriage['classification']): string {
  return FEEDBACK_CLASS_LABELS[classification]
}

export function feedbackDecisionLabel(decision: FeedbackTriage['decision']): string {
  return FEEDBACK_DECISION_LABELS[decision]
}

/**
 * The architect analysis of a failed Factory execution, read defensively from `attributes.failureDiagnosis` (absent for an item the analysis
 * never touched, and for every watch that left the failure response on ALERT_ONLY). An unknown phase is not guessed: the analysis is not shown.
 */
export function itemDiagnosis(item: Incident): FailureDiagnosis | undefined {
  const raw = item.attributes?.['failureDiagnosis']
  if (!isRecord(raw)) return undefined
  const phase = PHASES.find((p) => p === raw['phase'])
  if (!phase) return undefined
  return {
    phase,
    agent: text(raw['agent']),
    classification: CLASSES.find((c) => c === raw['classification']),
    summary: text(raw['summary']),
    cause: text(raw['cause']),
    causeEstablished: raw['causeEstablished'] === true,
    remediation: text(raw['remediation']),
    evidenceRefs: textList(raw['evidenceRefs']),
    evidenceComplete: raw['evidenceComplete'] === true,
    evidenceNotes: textList(raw['evidenceNotes']),
    groundingNotes: textList(raw['groundingNotes']),
    unavailableReason: text(raw['unavailableReason']),
    ticket: TICKETS.find((t) => t === raw['ticket']) ?? 'NONE',
    ticketKey: text(raw['ticketKey']),
    ticketNote: text(raw['ticketNote']),
    ticketMayExist: raw['ticketMayExist'] === true,
    label: text(raw['label']),
    summarySent: raw['summarySent'] === true,
    lastError: text(raw['lastError']),
  }
}

/** The active statuses of a blocker: its pull request is not merged yet. */
const BLOCKER_ACTIVE: Incident['status'][] = ['DETECTED', 'TICKETED', 'FIXING', 'IN_REVIEW', 'BLOCKED', 'NEEDS_INFO']

/**
 * The sequencing the supervisor stored on an item (`attributes.sequencing`), read defensively; undefined when the item was never sequenced.
 * An item with nothing to say (no blocker, no reason, no question, no footprint) is not shown as sequenced.
 */
export function itemSequencing(item: Incident): ItemSequencing | undefined {
  const raw = item.attributes?.['sequencing']
  if (!isRecord(raw)) return undefined
  const footprint: Record<string, unknown> = isRecord(raw['footprint']) ? raw['footprint'] : {}
  const rawQuestion = raw['question']
  const question: Record<string, unknown> | undefined = isRecord(rawQuestion) ? rawQuestion : undefined
  const options: unknown[] = question && Array.isArray(question['options']) ? question['options'] : []
  const state: ItemSequencing = {
    footprint: {
      modules: textList(footprint['modules']),
      files: textList(footprint['files']),
      summary: text(footprint['summary']) ?? '',
    },
    waitForIds: textList(raw['waitForIds']),
    waitForKeys: textList(raw['waitForKeys']),
    reason: text(raw['reason']),
    question:
      question && text(question['id'])
        ? {
            id: text(question['id']) as string,
            prompt: text(question['prompt']) ?? '',
            options: options
              .filter(isRecord)
              .map((o) => ({ id: text(o['id']) ?? '', label: text(o['label']) ?? '' }))
              .filter((o) => o.id),
            answeredChoice: text(question['answeredChoice']),
            answeredAt: text(question['answeredAt']),
          }
        : undefined,
    decidedAt: text(raw['decidedAt']),
    manual: raw['manual'] === true,
  }
  const empty =
    state.waitForIds.length === 0 &&
    state.waitForKeys.length === 0 &&
    !state.question &&
    !state.reason &&
    state.footprint.files.length === 0 &&
    state.footprint.modules.length === 0
  return empty ? undefined : state
}

/**
 * What an item waits for before its Factory workflow starts: its blockers that have not merged yet (named by key), or a question the user has not
 * answered. Undefined when nothing holds it (never sequenced, released, or every blocker merged). [all] are the listed items, to read the blockers'
 * statuses; a blocker that is not listed is taken as still active (the supervisor, not the cockpit, decides when it is released).
 */
export function itemHeldBy(item: Incident, all: Incident[]): { keys: string[]; question: boolean } | undefined {
  if (!['DETECTED', 'TICKETED'].includes(item.status) || item.workflowId) return undefined
  const s = itemSequencing(item)
  if (!s) return undefined
  const question = !!s.question && !s.question.answeredChoice
  const keys = s.waitForKeys.length > 0 ? s.waitForKeys : s.waitForIds
  const pending = keys.filter((key, index) => {
    const blocker = all.find(
      (i) =>
        i.id === s.waitForIds[index] ||
        i.id === key ||
        i.jiraKey === key ||
        i.externalKey === key ||
        i.externalKey?.endsWith(`#${key.replace('#', '')}`)
    )
    return !blocker || BLOCKER_ACTIVE.includes(blocker.status) || blocker.status === 'FAILED'
  })
  return pending.length > 0 || question ? { keys: pending, question } : undefined
}

export type ProcessingStage =
  | 'HISTORY'
  | 'READY'
  | 'ALERTED'
  | 'ANALYSING'
  | 'ANALYSED'
  | 'UNAVAILABLE'
  | 'TICKETED'
  | 'FIXING'
  | 'IN_REVIEW'

/**
 * Where a Factory execution is in its TREATMENT, as opposed to what Factory says of the execution itself (`item.status` FAILED = the execution failed).
 * A projection of what is already stored (status, `runEvent` / `runNotified`, the `failureDiagnosis` state, the PR), never a status of its own: nothing
 * is written for it, and nothing is claimed that the stored state does not prove.
 */
export interface FactoryProcessing {
  stage: ProcessingStage
  label: string
  tone: 'ok' | 'warn' | 'bad' | 'info' | ''
  /** What the stage alone does not say (a ticket that failed, a summary Slack has not got, the last error of a step). */
  notes: string[]
}

function processing(
  stage: ProcessingStage,
  label: string,
  tone: FactoryProcessing['tone'],
  notes: string[] = []
): FactoryProcessing {
  return { stage, label, tone, notes }
}

/**
 * The treatment stage of a Factory execution item (undefined for every other kind, and for an execution that is not a failure: running, waiting, completed
 * without anything to treat). READY: a failure nobody has treated yet. ANALYSING: the architect works on it (queued: still READY). ANALYSED: the diagnosis
 * is in, whatever happened to Slack or Jira (those are said in the notes, a ticket that failed is never hidden by it). UNAVAILABLE: the analysis could not
 * be done, never ANALYSED. TICKETED: a Jira ticket was CREATED for the diagnosis. FIXING / IN_REVIEW: only with the proof stored on the item (a workflow id,
 * a declared pull request URL), never from the status alone. There is NO resolved stage: the status RESOLVED of an execution only says that Factory reports
 * it completed (the source), it is not a repair, and nothing stores a repair being confirmed. Nothing here starts a repair.
 */
export function itemProcessing(item: Incident): FactoryProcessing | undefined {
  if (itemKind(item) !== KIND_FACTORY_RUNS) return undefined
  switch (item.status) {
    case 'BASELINE':
      return processing('HISTORY', 'History (not treated)', '', [
        'recorded as history by an earlier version: a failure is treated again at one of the next checks',
      ])
    case 'IN_REVIEW':
      return item.pullRequestUrl ? processing('IN_REVIEW', 'PR in review', 'info') : undefined
    case 'FIXING':
      return item.workflowId ? processing('FIXING', 'Factory running', 'info') : undefined
    case 'FAILED':
      break
    default:
      return undefined
  }
  const d = itemDiagnosis(item)
  if (!d) {
    const event = attribute(item, 'runEvent')
    if (!event) return undefined
    return attribute(item, 'runNotified') === event
      ? processing('ALERTED', 'Alerted (no analysis)', '')
      : processing('READY', 'Ready', 'warn')
  }
  const notes: string[] = []
  const ticketProblem = d.ticket === 'FAILED' || d.ticket === 'UNCERTAIN' || d.ticket === 'PENDING'
  if (d.ticket === 'FAILED') notes.push(`Jira ticket failed${d.ticketNote ? `: ${d.ticketNote}` : ''}`)
  if (d.ticket === 'UNCERTAIN') notes.push('Jira ticket unconfirmed: it may exist, reconcile it by hand')
  if (d.ticket === 'PENDING') notes.push('Jira ticket pending')
  if ((d.phase === 'DIAGNOSED' || d.phase === 'UNAVAILABLE') && !d.summarySent) notes.push('Slack summary not sent yet')
  if (d.phase !== 'DIAGNOSED' && d.phase !== 'UNAVAILABLE' && d.lastError) notes.push(`last error: ${d.lastError}`)
  switch (d.phase) {
    case 'QUEUED':
      return processing('READY', 'Ready', 'warn', ['queued: waiting for analysis capacity', ...notes])
    case 'STARTING':
    case 'ANALYSING':
      return processing('ANALYSING', 'Analysing', 'info', notes)
    case 'UNAVAILABLE':
      return processing('UNAVAILABLE', 'Analysis unavailable', 'warn', [
        d.unavailableReason ?? 'the analysis could not be done',
        ...notes,
      ])
    case 'DIAGNOSED':
      return d.ticket === 'CREATED'
        ? processing('TICKETED', 'Ticketed', 'info', notes)
        : processing('ANALYSED', 'Analysed', ticketProblem ? 'warn' : 'ok', notes)
  }
}

/**
 * What the stage filter of a Factory watch can ask for: a treatment stage, or NONE = the executions that have no treatment stage (running, waiting for a human,
 * completed, finished otherwise, or a failure with nothing to treat), which the stages alone cannot reach. Empty = every item.
 */
export type StageFilterValue = ProcessingStage | 'NONE' | ''

/** The listed items that are in [stage] of their treatment (all of them for an empty stage, the ones without any stage for NONE). Client side: the stage is a projection, the API only filters by status. */
export function itemsInStage(items: Incident[], stage: StageFilterValue): Incident[] {
  if (!stage) return items
  if (stage === 'NONE') return items.filter((i) => itemProcessing(i) === undefined)
  return items.filter((i) => itemProcessing(i)?.stage === stage)
}

/** How many of the listed Factory failures still wait for their treatment (READY, or the architect working on them). */
export function countToTreat(items: Incident[]): number {
  return items.filter((i) => {
    const stage = itemProcessing(i)?.stage
    return stage === 'READY' || stage === 'ANALYSING'
  }).length
}

/** Scalar attributes worth a row (the log-shaped and the internal ones are left out), "jira_status" → "Jira status". */
export function itemAttributeRows(item: Incident, limit = 12): { label: string; value: string }[] {
  const shown = new Set(['service', 'errorType', 'pattern', 'frames', ...INTERNAL_ATTRIBUTES])
  const rows: { label: string; value: string }[] = []
  for (const [key, value] of Object.entries(item.attributes ?? {})) {
    if (shown.has(key)) continue
    if (typeof value !== 'string' && typeof value !== 'number' && typeof value !== 'boolean') continue
    const text = String(value)
    if (!text) continue
    const words = key
      .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
      .replace(/[_-]+/g, ' ')
      .toLowerCase()
    // The status of a ticket in Jira is not the status of the item in the watch: say which one this is.
    const label =
      key === 'status' && itemKind(item) === KIND_JIRA
        ? 'Ticket status'
        : words.charAt(0).toUpperCase() + words.slice(1)
    rows.push({
      label,
      value: text.length > 300 ? `${text.slice(0, 300)}…` : text,
    })
    if (rows.length >= limit) break
  }
  return rows
}

function baseOf(url: string | undefined): string | undefined {
  if (!url) return undefined
  try {
    const parsed = new URL(url)
    return parsed.protocol === 'http:' || parsed.protocol === 'https:'
      ? `${parsed.protocol}//${parsed.host}`
      : undefined
  } catch {
    return undefined
  }
}

/** The `links` of an item, whatever their shape (list of URLs, of {url,label}, or a name → URL map). */
export function itemLinks(item: Incident): { label: string; url: string }[] {
  const out: { label: string; url: string }[] = []
  const add = (url: unknown, label: unknown): void => {
    if (!isHttpUrl(url) || out.some((l) => l.url === url)) return
    let host = url
    try {
      host = new URL(url).host
    } catch {
      // keep the raw URL as label
    }
    out.push({ url, label: typeof label === 'string' && label ? label : host })
  }
  const links = item.links
  if (Array.isArray(links)) {
    for (const entry of links) {
      if (isRecord(entry)) {
        add(entry['url'] ?? entry['href'], entry['label'] ?? entry['name'] ?? entry['kind'] ?? entry['type'])
      } else {
        add(entry, undefined)
      }
    }
  } else if (isRecord(links)) {
    for (const [name, entry] of Object.entries(links)) {
      if (isRecord(entry)) add(entry['url'] ?? entry['href'], entry['label'] ?? name)
      else add(entry, name)
    }
  }
  return out
}

/**
 * Link to a Jira ticket: a link of the item that points at it, else (source ticket of a Jira item only) its URL
 * attribute, else the Jira site of the watch's pasted URL + /browse/KEY. Undefined when nothing tells where Jira is
 * (a ticket created from Datadog logs, for instance): the key is then shown without a link.
 */
export function jiraIssueUrl(key: string | undefined, item: Incident, originUrl?: string): string | undefined {
  if (!key) return undefined
  const fromLinks = itemLinks(item).find((l) => l.url.includes(key))
  if (fromLinks) return fromLinks.url
  if (itemKind(item) !== KIND_JIRA) return undefined
  for (const name of ['issueUrl', 'jiraUrl', 'browseUrl', 'url']) {
    const value = item.attributes?.[name]
    if (isHttpUrl(value)) return value
  }
  const base = baseOf(originUrl)
  return base ? `${base}/browse/${encodeURIComponent(key)}` : undefined
}

/** What the main link of an item points at: its Datadog logs, its GitHub issue or run, else its source. */
function mainLinkLabel(item: Incident): string {
  switch (itemKind(item)) {
    case 'GITHUB_ISSUES':
      return 'GitHub issue'
    case 'GITHUB_ACTIONS':
      return 'GitHub run'
    case 'SLACK_CHANNEL':
      return 'Slack message'
    case KIND_DATADOG:
      return 'Log Explorer'
    default:
      return 'Source'
  }
}

/** External links of an item (Datadog Log Explorer, GitHub issue / run, `links`), without the ticket and the pull request shown apart. */
export function itemExternalLinks(item: Incident, ticketUrl?: string): { label: string; url: string }[] {
  const out: { label: string; url: string }[] = []
  if (item.datadogUrl) out.push({ label: mainLinkLabel(item), url: item.datadogUrl })
  for (const link of itemLinks(item)) {
    if (link.url === ticketUrl || link.url === item.pullRequestUrl || out.some((l) => l.url === link.url)) continue
    out.push(link)
  }
  return out
}
