import { FailureAnalysis } from './models'

/** Same rules as the service (`WatchService.AGENT_NAME` / `JIRA_PROJECT`): an agent is addressed as `@name` and AgentOS reads a mention as `[\w-]+`. */
const ARCHITECT_NAME = /^[A-Za-z0-9_][A-Za-z0-9_-]{0,63}$/
const JIRA_PROJECT = /^[A-Z][A-Z0-9_]+$/

/**
 * Why a failure analysis cannot be saved, or null. The agent is needed by DIAGNOSE and DIAGNOSE_AND_TICKET (the service may configure a default, so
 * a blank agent is accepted here and refused by the service at start when none exists); the Jira project is needed by DIAGNOSE_AND_TICKET and is
 * never guessed. ALERT_ONLY has nothing to check.
 */
export function failureAnalysisProblem(analysis: FailureAnalysis): string | null {
  if (analysis.response === 'ALERT_ONLY') return null
  const agent = analysis.architectAgent?.trim() ?? ''
  const project = analysis.jiraProjectKey?.trim() ?? ''
  if (agent && !ARCHITECT_NAME.test(agent)) {
    return 'The architect agent name takes letters, digits, _ and - only (a dot or a space would address another agent).'
  }
  if (analysis.response === 'DIAGNOSE_AND_TICKET') {
    if (!project) return 'A Jira project is required to create the ticket of a technical failure: it is never guessed.'
    if (!JIRA_PROJECT.test(project)) return 'The Jira project looks like ABC (capital letters, digits, _).'
  }
  return null
}
