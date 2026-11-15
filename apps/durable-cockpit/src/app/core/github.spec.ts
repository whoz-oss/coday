import { detectKind, kindExamples, kindHint, normalizeSourceKinds, pasteHelp } from './inspect'
import {
  EMPTY_RUN_OPTIONS,
  mergeRunOptions,
  runFilterTags,
  runOptionsError,
  runOptionsOf,
  runsQuery,
  withRunOptions,
} from './github'
import { itemExternalLinks, itemTicketKey, itemTitle } from './items'
import { sourceKindIcon, sourceKindLabel } from './labels'
import { Incident, isGithubKind, WatchSource } from './models'

function runsSource(config: Record<string, unknown> = {}): WatchSource {
  return {
    id: 'gh-actions-1',
    kind: 'GITHUB_ACTIONS',
    title: 'Runs',
    query: 'repo:acme/app',
    enabled: true,
    config: { repo: 'acme/app', ...config },
  }
}

describe('detection of GitHub addresses', () => {
  it('tells issues, searches and Actions pages apart, and takes the repository URL followed by a search', () => {
    expect(detectKind('https://github.com/acme/app/issues?q=is%3Aopen+label%3Abug')).toBe('GITHUB_ISSUES')
    expect(detectKind('https://github.com/acme/app/issues')).toBe('GITHUB_ISSUES')
    expect(detectKind('https://github.com/issues?q=repo%3Aacme%2Fapp')).toBe('GITHUB_ISSUES')
    expect(detectKind('https://github.com/search?q=repo%3Aacme%2Fapp&type=issues')).toBe('GITHUB_ISSUES')
    expect(detectKind('https://github.com/acme/app label:bug is:open')).toBe('GITHUB_ISSUES')
    expect(detectKind('repo:acme/app is:open label:bug')).toBe('GITHUB_ISSUES')
    expect(detectKind('https://github.com/acme/app/actions')).toBe('GITHUB_ACTIONS')
    expect(detectKind('https://github.com/acme/app/actions/workflows/ci.yml?query=branch%3Amain')).toBe(
      'GITHUB_ACTIONS'
    )
    expect(detectKind('actions repo:acme/app workflow:ci.yml branch:main')).toBe('GITHUB_ACTIONS')
  })

  it('recognizes no other GitHub page, nor another host that looks like one', () => {
    expect(detectKind('https://github.com/acme/app')).toBeNull()
    expect(detectKind('https://github.com/acme/app/pull/12')).toBeNull()
    expect(detectKind('https://github.com/search?q=x&type=code')).toBeNull()
    expect(detectKind('https://evil.example/acme/app/actions')).toBeNull()
  })

  it('keeps detecting Jira and Datadog as before', () => {
    expect(detectKind('https://acme.atlassian.net/issues/?filter=10042')).toBe('JIRA')
    expect(detectKind('project = PROJ AND type = Bug')).toBe('JIRA')
    expect(detectKind('abc-def-ghi')).toBe('DATADOG_LOGS')
  })
})

describe('GitHub kinds in the form texts and labels', () => {
  it('names them, gives them an icon, and flags them as GitHub kinds', () => {
    expect(sourceKindLabel('GITHUB_ISSUES')).toBe('GitHub issues')
    expect(sourceKindLabel('GITHUB_ACTIONS')).toBe('GitHub Actions runs')
    expect(sourceKindIcon('GITHUB_ISSUES')).toBe('bug_report')
    expect(sourceKindIcon('GITHUB_ACTIONS')).toBe('play_circle')
    expect(isGithubKind('GITHUB_ISSUES') && isGithubKind('GITHUB_ACTIONS')).toBe(true)
    expect(isGithubKind('JIRA') || isGithubKind(undefined)).toBe(false)
  })

  it('builds the placeholder, the hint and the help sentence from them, the service wording first', () => {
    const kinds = normalizeSourceKinds([
      { kind: 'GITHUB_ISSUES' },
      { kind: 'GITHUB_ACTIONS', inspectHint: 'from the service' },
    ])
    expect(kindExamples(kinds[0])[0]).toContain('github.com/acme/app/issues')
    expect(kindHint(kinds[0])).toContain('unassigned')
    expect(kindHint(kinds[0])).toContain('mode Fix')
    expect(kindHint(kinds[1])).toBe('from the service')
    expect(pasteHelp(kinds)).toBe(
      'Paste a GitHub issues address or search or a GitHub Actions address: the type is detected.'
    )
  })

  it('reads the modes, the reason and the option fields the service sends for a kind', () => {
    const [actions, jira] = normalizeSourceKinds([
      {
        kind: 'GITHUB_ACTIONS',
        modes: ['ALERT'],
        modesNote: 'Mode FIX is not supported',
        options: [
          { key: 'branch', label: 'Branch', type: 'string', default: '' },
          { key: 'notifySuccess', label: 'Also success', type: 'boolean', default: false },
          { label: 'no key' },
        ],
      },
      { kind: 'JIRA', modes: ['ALERT', 'TICKET', 'FIX', 'NOPE'] },
    ])
    expect(actions.modes).toEqual(['ALERT'])
    expect(actions.modesNote).toBe('Mode FIX is not supported')
    expect(actions.optionFields?.map((o) => o.key)).toEqual(['branch', 'notifySuccess'])
    expect(jira.modes).toEqual(['ALERT', 'TICKET', 'FIX'])
  })
})

describe('options of a GitHub Actions source', () => {
  it('reads the stored options, empty when absent', () => {
    expect(runOptionsOf(undefined)).toEqual(EMPTY_RUN_OPTIONS)
    expect(runOptionsOf(runsSource({ workflow: ' ci.yml ', branch: 'main', notifySuccess: 'true' }))).toEqual({
      workflow: 'ci.yml',
      branch: 'main',
      event: '',
      actor: '',
      notifySuccess: true,
    })
  })

  it('refuses what the service refuses, accepts empty as no filter', () => {
    expect(runOptionsError(EMPTY_RUN_OPTIONS)).toBeNull()
    expect(
      runOptionsError({
        ...EMPTY_RUN_OPTIONS,
        workflow: 'ci.yml',
        branch: 'release/1.2',
        event: 'push',
        actor: 'jane-doe',
      })
    ).toBeNull()
    expect(runOptionsError({ ...EMPTY_RUN_OPTIONS, workflow: '../x' })).toContain('Invalid workflow')
    expect(runOptionsError({ ...EMPTY_RUN_OPTIONS, branch: 'a b; rm -rf' })).toContain('Invalid branch')
    expect(runOptionsError({ ...EMPTY_RUN_OPTIONS, actor: 'x'.repeat(201) })).toContain('Invalid actor')
  })

  it('lays the edited options over the source, rewrites its readable query and clears a removed filter', () => {
    const edited = withRunOptions(runsSource({ branch: 'main' }), {
      ...EMPTY_RUN_OPTIONS,
      workflow: 'ci.yml',
      notifySuccess: true,
    })
    expect(edited.query).toBe('repo:acme/app workflow:ci.yml')
    expect(edited.config).toMatchObject({ repo: 'acme/app', workflow: 'ci.yml', branch: '', notifySuccess: true })
    expect(runsQuery('acme/app', { ...EMPTY_RUN_OPTIONS, branch: 'main', event: 'push' })).toBe(
      'repo:acme/app branch:main event:push'
    )
  })

  it('keeps the filters of the address for a field left empty, and lets a typed one win', () => {
    const fromAddress = { ...EMPTY_RUN_OPTIONS, workflow: 'ci.yml', branch: 'main' }
    expect(mergeRunOptions(fromAddress, EMPTY_RUN_OPTIONS)).toEqual(fromAddress)
    expect(
      mergeRunOptions(fromAddress, { ...EMPTY_RUN_OPTIONS, branch: 'dev', actor: 'jane', notifySuccess: true })
    ).toEqual({
      workflow: 'ci.yml',
      branch: 'dev',
      event: '',
      actor: 'jane',
      notifySuccess: true,
    })
  })

  it('shows the filters of a runs source as tags, none for an unfiltered one', () => {
    expect(runFilterTags(runsSource())).toEqual([])
    expect(runFilterTags(runsSource({ workflow: 'ci.yml', branch: 'main', notifySuccess: true }))).toEqual([
      'workflow: ci.yml',
      'branch: main',
      'also first-attempt successes',
    ])
  })
})

describe('links of GitHub items', () => {
  const base = {
    id: 'i1',
    watchId: 'w1',
    fingerprint: 'fp',
    category: 'UNKNOWN',
    critical: false,
    impact: 0,
    status: 'FAILED',
    occurrences: 1,
    lastWindowOccurrences: 1,
    firstSeen: 't',
    lastSeen: 't',
    verdicts: [],
    history: [],
    reopenCount: 0,
    createdAt: 't',
    updatedAt: 't',
  } as unknown as Incident

  it('labels the link of a run and of an issue after what it is, not as a Datadog Log Explorer', () => {
    expect(
      itemExternalLinks({
        ...base,
        sourceKind: 'GITHUB_ACTIONS',
        datadogUrl: 'https://github.com/acme/app/actions/runs/1',
      })
    ).toEqual([{ label: 'GitHub run', url: 'https://github.com/acme/app/actions/runs/1' }])
    expect(
      itemExternalLinks({ ...base, sourceKind: 'GITHUB_ISSUES', datadogUrl: 'https://github.com/acme/app/issues/1' })[0]
        .label
    ).toBe('GitHub issue')
    expect(itemExternalLinks({ ...base, datadogUrl: 'https://dd/logs' })[0].label).toBe('Log Explorer')
  })

  it('never takes a GitHub item for a Jira ticket, and names it by its title', () => {
    const issue = {
      ...base,
      sourceKind: 'GITHUB_ISSUES',
      title: '[acme/app#12] Login fails',
      externalKey: 'acme/app#12',
    }
    expect(itemTicketKey(issue)).toBeUndefined()
    expect(itemTitle(issue)).toBe('[acme/app#12] Login fails')
  })
})
