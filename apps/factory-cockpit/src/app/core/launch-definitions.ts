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

/** Why a definition cannot be launched, in words. An absent code is a generic text; an unknown code is quoted. */
export function blockedReasonLabel(code: string | null | undefined): string {
  switch (code) {
    case 'WORKFLOW_DEFINITION_CONFLICT':
      return 'Registry and repository hold different content for this version. Publish the change under a new version.'
    case 'WORKFLOW_DEFINITION_VERSION_ARCHIVED':
      return 'The registry copy of this version is archived and the repository file is different. Publish the file under a new version.'
    case 'WORKFLOW_DEFINITION_DEPRECATED':
      return 'This version is archived.'
    case 'WORKSTREAM_BOUNDARY_VIOLATION':
      return 'This workflow is not allowed in this workstream.'
    case null:
    case undefined:
    case '':
      return 'Not launchable.'
    default:
      return `Not launchable (${code}).`
  }
}

/**
 * The registry hash and the repository hash of a definition row, whichever source the row stands for.
 * A registry row carries the file hash in `repoDefinitionHash`, a repository-only row carries the registry one in
 * `registryDefinitionHash`. A hash the backend did not send is `null`.
 */
export function sourceHashes(definition: WorkflowDefinition): { registry: string | null; repo: string | null } {
  const registry = !definition.sources?.length || definition.sources.includes('REGISTRY')
  return registry
    ? { registry: definition.definitionHash ?? null, repo: definition.repoDefinitionHash ?? null }
    : { registry: definition.registryDefinitionHash ?? null, repo: definition.definitionHash ?? null }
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
