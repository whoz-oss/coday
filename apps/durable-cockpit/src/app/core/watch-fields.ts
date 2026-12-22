import {
  isAlertOnlyKind,
  KIND_DATADOG,
  KIND_FACTORY_RUNS,
  KIND_GITHUB_ACTIONS,
  KIND_GITHUB_ISSUES,
  KIND_JIRA,
  KIND_SLACK_CHANNEL,
  FeedbackRoutingMode,
  SourceKind,
  SupervisorWakeup,
  WatchMode,
} from './models'

/**
 * Which settings of the watch form apply to a kind of source and a mode, in one place: the form shows these and nothing else
 * (a hidden field keeps its value, so an edit never loses what a watch stored). Mirrors what the service reads:
 * the deterministic rules only gate logs, readiness only tickets and issues, the baseline tickets, issues and Factory executions,
 * the Factory settings only mode FIX, the storm threshold only a mode that acts.
 */
export interface WatchFields {
  /** More than one mode: the form asks what durable does with what it finds. */
  modeQuestion: boolean
  /** Datadog: occurrences, criticality threshold, log levels, always-critical services, ignored patterns. */
  logRules: boolean
  /** Jira: the statuses watched. */
  ticketStatuses: boolean
  /** Jira and GitHub issues: the JEV readiness analysis. */
  readiness: boolean
  /** What the baseline of the first check ignores, null when the kind has no baseline setting (the other kinds keep their own, hidden). */
  baseline: BaselineScope | null
  /** Datadog in TICKET / FIX: the Jira project of the tickets durable creates. */
  jiraProject: boolean
  /** Mode FIX: workflow type, destination namespace, caps. */
  factoryRun: boolean
  /** Jira in FIX: transitions when the run starts and when the PR is open. */
  transitions: boolean
  /** Jira and GitHub issues in FIX: hold several Ready items for the supervisor's ordering. */
  holdMultiReady: boolean
  /** A mode that acts (not ALERT): above N new critical items, alert only. */
  stormThreshold: boolean
}

/** What the opt-in baseline leaves alone at the first check: the tickets and issues already there, or the Factory executions already failed. */
export type BaselineScope = 'items' | 'failures'

export function baselineScope(kind: SourceKind): BaselineScope | null {
  if (kind === KIND_JIRA || kind === KIND_GITHUB_ISSUES) return 'items'
  return kind === KIND_FACTORY_RUNS ? 'failures' : null
}

export function watchFields(kind: SourceKind, mode: WatchMode, modes: WatchMode[]): WatchFields {
  const acting = !isAlertOnlyKind(kind) && mode !== 'ALERT'
  const ticketLike = kind === KIND_JIRA || kind === KIND_GITHUB_ISSUES
  const fix = acting && mode === 'FIX'
  return {
    modeQuestion: !isAlertOnlyKind(kind) && modes.length > 1,
    logRules: kind === KIND_DATADOG,
    ticketStatuses: kind === KIND_JIRA,
    readiness: ticketLike,
    baseline: baselineScope(kind),
    jiraProject: kind === KIND_DATADOG && acting,
    factoryRun: fix,
    transitions: kind === KIND_JIRA && fix,
    holdMultiReady: ticketLike && fix,
    stormThreshold: acting,
  }
}

/** The label of the baseline checkbox. */
export function baselineLabel(scope: BaselineScope, itemWord: string): string {
  return scope === 'failures'
    ? 'Ignore failures already present at the first check'
    : `Ignore the ${itemWord}s already there at start`
}

/** Under the baseline checkbox: what off and on mean, in plain words. */
export function baselineHint(scope: BaselineScope): string {
  return scope === 'failures'
    ? 'Off (default): failures are treated like any other. On: for each Factory namespace, the failures its first successful read returns are kept as history, never told on Slack, diagnosed nor ticketed. With all workstreams, a namespace or workstream read for the first time later gets its own baseline. Executions in progress or waiting for a human stay monitored. Only the failures that read returns are covered (the list is bounded), not a date. Changing this later does not redo a namespace already read: its history stays ignored, even if you turn this off.'
    : 'Off (default): they are treated at the first check, within the caps.'
}

/** The baseline setting of a watch, for its detail page. */
export function baselineText(scope: BaselineScope, baseline: boolean | undefined): string {
  if (scope === 'failures')
    return baseline
      ? 'On: per Factory namespace, the failures its first successful read returns are kept as history. Running and waiting executions are still monitored. Turning it off later does not bring that history back.'
      : 'Off: failures are treated like any other (history already recorded for a namespace stays ignored)'
  return baseline ? 'Ignored (recorded at the first check)' : 'Treated at the first check'
}

/** The answer of "What does durable do with what it finds?", in plain words for the kind. */
export function modeLabel(kind: SourceKind, mode: WatchMode): string {
  if (mode === 'ALERT') return 'Tell us on Slack'
  if (kind === KIND_DATADOG)
    return mode === 'TICKET' ? 'Open a Jira ticket per finding' : 'Open a ticket and start a Factory fix'
  if (kind === KIND_JIRA)
    return mode === 'TICKET'
      ? 'Also comment on a ticket what it lacks'
      : 'Comment, and start a Factory fix for each ready ticket'
  if (kind === KIND_GITHUB_ISSUES) return 'Start a Factory fix for each ready issue'
  return mode === 'TICKET' ? 'Alert + Jira ticket' : 'Alert + ticket + Factory workflow'
}

/**
 * What an alert-only kind does, said once instead of a question with one answer. None for a Slack feedback channel: what happens to its
 * messages is its feedback routing, said right below.
 */
export function alertOnlyNote(kind: SourceKind): string | null {
  if (!isAlertOnlyKind(kind) || kind === KIND_SLACK_CHANNEL) return null
  return 'durable tells you on Slack; it never creates a ticket nor starts a Factory run for this kind. Tell the Supervisor below what to do with the results.'
}

/**
 * A warning when the instructions would never be read: the Supervisor gets them with a wake-up, and "on workflow failure" never
 * wakes it for a watch that starts no workflow (every mode but FIX).
 */
export function supervisorHint(
  kind: SourceKind,
  mode: WatchMode,
  wakeup: SupervisorWakeup,
  instructions: string
): string | null {
  const startsRuns = !isAlertOnlyKind(kind) && mode === 'FIX'
  if (instructions.trim() && wakeup === 'ON_FAILURE' && !startsRuns)
    return 'This watch starts no Factory run, so "On workflow failure" never wakes the Supervisor: these instructions would not be read. Pick "When something new happens".'
  return null
}

/** The wake-up a new watch starts with: the Supervisor follows what is new, whatever the kind. */
export const DEFAULT_SUPERVISOR_WAKEUP: SupervisorWakeup = 'ON_ACTIVITY'

/** One line saying what the collapsed "Advanced" block holds, so nothing is hidden without being said. */
export function advancedSummary(
  fields: WatchFields,
  v: {
    agentConfigId: string
    maxWorkflowsPerSweep: number
    maxWorkflowsPerDay: number
    stormThreshold: number
    ignorePatterns: string
    baseline: boolean
  },
  slack: boolean
): string {
  const parts = [v.agentConfigId.trim() ? `scheduler agent ${v.agentConfigId.trim()}` : 'default scheduler agent']
  if (fields.factoryRun) parts.push(`${v.maxWorkflowsPerSweep} runs per check, ${v.maxWorkflowsPerDay} per day`)
  if (fields.stormThreshold) parts.push(`too many at once above ${v.stormThreshold}`)
  if (fields.logRules) {
    const n = v.ignorePatterns.split('\n').filter((l) => l.trim()).length
    parts.push(n ? `${n} ignored pattern${n > 1 ? 's' : ''}` : 'no ignored pattern')
  }
  if (fields.baseline) {
    const what = fields.baseline === 'failures' ? 'failures already there at first read' : 'already there at start'
    parts.push(`${what}: ${v.baseline ? 'ignored' : 'treated'}`)
  }
  if (slack) parts.push('feedback limits and integrations')
  return parts.join(' · ')
}

/** Where a Slack feedback watch stands, under its instructions: a new one starts as a preview, then goes live from the watch page. */
export function feedbackRoutingNote(mode: FeedbackRoutingMode, editing: boolean): string {
  switch (mode) {
    case 'SIMULATE':
      return editing
        ? 'Preview: each message shows what durable would answer; nothing is sent. Press Go live on the watch page when it is right.'
        : 'It starts as a preview: each message shows what durable would answer, nothing is sent. Go live from the watch page when it is right.'
    case 'ON':
      return 'Live: the authors get the answers in the thread.'
    default:
      return 'Sorting only: messages are sorted, nobody is asked and nothing is sent (Advanced to change it).'
  }
}

/**
 * The name of the field that says what to watch, once the kind is known: a Slack watch asks for a channel, not "a URL or a query".
 * Before the kind is known (nothing pasted, nothing chosen), the field takes any address and the kind is detected from it.
 */
export function sourceField(kind: SourceKind | null): { label: string; placeholder: string } | null {
  switch (kind) {
    case KIND_SLACK_CHANNEL:
      return {
        label: 'Channel to watch',
        placeholder: 'https://<workspace>.slack.com/archives/C0123ABCD or slack:C0123ABCD',
      }
    case KIND_JIRA:
      return {
        label: 'Jira filter, board or JQL',
        placeholder: 'https://<site>.atlassian.net/issues/?filter=12345 or project = SUP AND status = Ready',
      }
    case KIND_DATADOG:
      return { label: 'Datadog dashboard', placeholder: 'https://app.datadoghq.eu/dashboard/abc-123-def' }
    case KIND_GITHUB_ISSUES:
      return {
        label: 'GitHub issues address or search',
        placeholder: 'https://github.com/acme/app/issues or repo:acme/app label:bug',
      }
    case KIND_GITHUB_ACTIONS:
      return {
        label: 'GitHub repository or workflow',
        placeholder: 'https://github.com/acme/app/actions/workflows/ci.yml',
      }
    default:
      return null
  }
}
