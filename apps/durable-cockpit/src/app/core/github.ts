import { KIND_GITHUB_ACTIONS, WatchSource } from './models'

/**
 * The options of a GitHub Actions source, as the form edits them (stored in `WatchSource.config`). The patterns are the ones of the
 * service (`RunFilter`): the form refuses what the service would refuse, with the same words, before anything is sent.
 */
export interface GithubRunOptions {
  workflow: string
  branch: string
  event: string
  actor: string
  notifySuccess: boolean
}

export const EMPTY_RUN_OPTIONS: GithubRunOptions = {
  workflow: '',
  branch: '',
  event: '',
  actor: '',
  notifySuccess: false,
}

const WORKFLOW = /^[A-Za-z0-9_.-]{1,100}$/
const VALUE = /^[A-Za-z0-9_./@+=,:-]{1,200}$/

/** The options stored on a source (an absent or non-text one is empty). */
export function runOptionsOf(source: WatchSource | undefined): GithubRunOptions {
  const config = source?.config ?? {}
  const str = (key: string): string => (typeof config[key] === 'string' ? (config[key] as string).trim() : '')
  return {
    workflow: str('workflow'),
    branch: str('branch'),
    event: str('event'),
    actor: str('actor'),
    notifySuccess: config['notifySuccess'] === true || config['notifySuccess'] === 'true',
  }
}

/** Why these options cannot be saved, or null. Empty fields mean "no filter". */
export function runOptionsError(options: GithubRunOptions): string | null {
  if (options.workflow && !WORKFLOW.test(options.workflow)) {
    return `Invalid workflow "${options.workflow}": a file name (ci.yml) or an id.`
  }
  for (const key of ['branch', 'event', 'actor'] as const) {
    const value = options[key]
    if (value && !VALUE.test(value)) return `Invalid ${key} "${value}": letters, digits and . _ - / @ + = , : only.`
  }
  return null
}

/** The readable query of a runs source (what the service shows as its query): `repo:acme/app workflow:ci.yml branch:main`. */
export function runsQuery(repo: string, options: GithubRunOptions): string {
  return [
    `repo:${repo}`,
    options.workflow && `workflow:${options.workflow}`,
    options.branch && `branch:${options.branch}`,
    options.event && `event:${options.event}`,
    options.actor && `actor:${options.actor}`,
  ]
    .filter((part): part is string => !!part)
    .join(' ')
}

/** The filters and options a runs source carries, as short tags for the watch page (an empty filter gives none). */
export function runFilterTags(source: WatchSource): string[] {
  const o = runOptionsOf(source)
  return [
    o.workflow && `workflow: ${o.workflow}`,
    o.branch && `branch: ${o.branch}`,
    o.event && `event: ${o.event}`,
    o.actor && `actor: ${o.actor}`,
    o.notifySuccess && 'also first-attempt successes',
  ].filter((tag): tag is string => !!tag)
}

/**
 * The options typed in the form laid over the ones the pasted address carries (a branch in its `?query=`, a workflow in its path):
 * a filter left empty keeps the one of the address, and the success switch is on when either says so.
 */
export function mergeRunOptions(fromAddress: GithubRunOptions, typed: GithubRunOptions): GithubRunOptions {
  return {
    workflow: typed.workflow || fromAddress.workflow,
    branch: typed.branch || fromAddress.branch,
    event: typed.event || fromAddress.event,
    actor: typed.actor || fromAddress.actor,
    notifySuccess: typed.notifySuccess || fromAddress.notifySuccess,
  }
}

/** The source with the edited options laid over its config (every key written, so that clearing a filter clears it). */
export function withRunOptions(source: WatchSource, options: GithubRunOptions): WatchSource {
  const repo = typeof source.config?.['repo'] === 'string' ? (source.config['repo'] as string) : ''
  return {
    ...source,
    kind: KIND_GITHUB_ACTIONS,
    query: repo ? runsQuery(repo, options) : source.query,
    config: { ...(source.config ?? {}), ...options },
  }
}
