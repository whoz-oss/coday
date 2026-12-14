import { FullWorkflowDefinition, WorkflowDefinition, WorkflowInputDefinition } from './factory-api.service'

/**
 * Pure helpers of the "Launch a run" form: grouping of the registered definitions by workflow name, semantic-version
 * ordering and the launch inputs a definition declares. No hash and no registry identity leaks into the UI: the
 * cockpit still submits the exact `definitionVersion` + `definitionHash` of the chosen definition.
 */

/** One workflow offered to the user, with its launchable versions, newest first. */
export interface LaunchWorkflowOption {
  workflowType: string
  versions: WorkflowDefinition[]
}

/** TS copy of the backend `WorkflowTicket.PATTERN_STRING` (Jira key, `#123`, `123`, `owner/repo#123`). */
export const TICKET_PATTERN =
  /^(?:(?:#|[A-Za-z0-9][A-Za-z0-9._-]{0,38}\/[A-Za-z0-9._-]{1,48}#)?[1-9][0-9]{0,11}|[A-Z][A-Z0-9]{1,15}-[1-9][0-9]{0,11})$/

/** Positive integer of at most 12 digits, as the backend `integer` input type. */
export const INTEGER_PATTERN = /^[1-9][0-9]{0,11}$/

/**
 * The implicit input of a definition without an `inputs` key: an optional, free-text ticket (at most 64 characters,
 * no format check), exactly the historical behaviour.
 */
export const LEGACY_TICKET_INPUT: WorkflowInputDefinition = {
  name: 'ticket',
  label: 'Ticket / Issue',
  type: 'ticket',
  required: false,
  help: 'ABC-123, #123 or owner/repo#123',
}

const SEMVER = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/

/** Where a definition comes from, as shown to the user. An absent `sources` is the registry (older backend). */
export type ProvenanceLabel = 'Registry' | 'Repo' | 'Registry + Repo'

export function provenanceLabel(sources?: readonly string[] | null): ProvenanceLabel {
  const registry = !sources?.length || sources.includes('REGISTRY')
  const repo = !!sources?.includes('REPO')
  if (registry && repo) return 'Registry + Repo'
  return repo ? 'Repo' : 'Registry'
}

/** Numeric `MAJOR.MINOR.PATCH` comparison (`1.10.0` > `1.9.0`); an invalid version sorts last. */
export function compareSemver(left: string | undefined, right: string | undefined): number {
  const a = SEMVER.exec(left ?? '')
  const b = SEMVER.exec(right ?? '')
  if (!a && !b) return 0
  if (!a) return -1
  if (!b) return 1
  for (let index = 1; index <= 3; index++) {
    const difference = Number(a[index]) - Number(b[index])
    if (difference !== 0) return difference
  }
  return 0
}

/** Groups launchable definitions by workflow type (sorted by name), each with its versions newest first. */
export function groupLaunchWorkflows(definitions: readonly WorkflowDefinition[]): LaunchWorkflowOption[] {
  const groups = new Map<string, WorkflowDefinition[]>()
  for (const definition of definitions) {
    if (!definition.workflowType) continue
    const bucket = groups.get(definition.workflowType) ?? []
    bucket.push(definition)
    groups.set(definition.workflowType, bucket)
  }
  return [...groups.entries()]
    .map(([workflowType, versions]) => ({
      workflowType,
      versions: [...versions].sort((left, right) => compareSemver(right.version, left.version)),
    }))
    .sort((left, right) => left.workflowType.localeCompare(right.workflowType))
}

/**
 * Launch inputs of a definition. An absent `inputs` key is the legacy contract (one optional ticket); an explicit
 * empty array means the definition accepts no input.
 */
export function declaredInputs(definition: Pick<WorkflowDefinition, 'definition'> | undefined | null): {
  inputs: WorkflowInputDefinition[]
  legacy: boolean
} {
  const declared: FullWorkflowDefinition['inputs'] = definition?.definition?.inputs
  if (!Array.isArray(declared)) return { inputs: [LEGACY_TICKET_INPUT], legacy: true }
  return { inputs: declared, legacy: false }
}
