import {
  FALLBACK_SOURCE_KINDS,
  detectKind,
  inspectPlaceholder,
  kindHint,
  normalizeInspect,
  normalizeSourceKinds,
  pasteHelp,
} from './inspect'

describe('detectKind', () => {
  it('recognizes Datadog dashboard URLs and bare ids', () => {
    expect(detectKind('https://app.datadoghq.eu/dashboard/abc-def-ghi/api-prod?x=1')).toBe('DATADOG_LOGS')
    expect(detectKind('https://app.datadoghq.com/dashboard/abc-123-xyz')).toBe('DATADOG_LOGS')
    expect(detectKind('https://app.ddog-gov.com/dashboard/abc-def-ghi')).toBe('DATADOG_LOGS')
    expect(detectKind('abc-def-ghi')).toBe('DATADOG_LOGS')
    expect(detectKind('  a1b-2c3-d4e  ')).toBe('DATADOG_LOGS')
  })

  it('recognizes Jira sites, filter / jql URLs and JQL text', () => {
    expect(detectKind('https://acme.atlassian.net/issues/?filter=10042')).toBe('JIRA')
    expect(detectKind('https://acme.atlassian.net/jira/dashboards/10001')).toBe('JIRA')
    expect(detectKind('https://jira.acme.com/issues/?jql=project%20%3D%20PROJ')).toBe('JIRA')
    expect(detectKind('https://acme.jira.com/browse/PROJ-1')).toBe('JIRA')
    expect(detectKind('project = PROJ AND type = Bug')).toBe('JIRA')
    expect(detectKind('assignee in (currentUser()) order by created DESC')).toBe('JIRA')
    expect(detectKind('order by created')).toBe('JIRA')
  })

  it('does not take a Datadog URL that is not a dashboard, nor an unknown address, for something', () => {
    expect(detectKind('https://app.datadoghq.eu/logs?query=error')).toBeNull()
    expect(detectKind('https://example.com/some/page')).toBeNull()
    expect(detectKind('hello world')).toBeNull()
    expect(detectKind('abcd-efg-hij')).toBeNull()
  })

  it('returns null for an empty input', () => {
    expect(detectKind('')).toBeNull()
    expect(detectKind('   ')).toBeNull()
    expect(detectKind(null)).toBeNull()
    expect(detectKind(undefined)).toBeNull()
  })
})

describe('source kinds', () => {
  it('reads examples and inspectHint when the service sends them, and tolerates their absence', () => {
    const kinds = normalizeSourceKinds([
      { kind: 'JIRA', label: 'Jira tickets', examples: ['project = X', 3, ''], inspectHint: 'Reads a JQL.' },
      { kind: 'DATADOG_LOGS' },
      'KIBANA',
    ])
    expect(kinds[0]).toMatchObject({ kind: 'JIRA', examples: ['project = X'], inspectHint: 'Reads a JQL.' })
    expect(kinds[1].examples).toBeUndefined()
    expect(kinds[2]).toEqual({ kind: 'KIBANA' })
  })

  it('falls back on every built-in kind when the answer is unreadable, so the type selector is always complete', () => {
    expect(normalizeSourceKinds('nope').map((k) => k.kind)).toEqual([
      'JIRA',
      'DATADOG_LOGS',
      'GITHUB_ISSUES',
      'GITHUB_ACTIONS',
      'FACTORY_RUNS',
    ])
    expect(normalizeSourceKinds('nope')).toBe(FALLBACK_SOURCE_KINDS)
  })

  it('keeps GitHub Actions alert-only and lets GitHub issues run in ALERT or FIX', () => {
    const byKind = (kind: string) => FALLBACK_SOURCE_KINDS.find((k) => k.kind === kind)
    expect(byKind('GITHUB_ACTIONS')?.modes).toEqual(['ALERT'])
    expect(byKind('GITHUB_ISSUES')?.modes).toEqual(['ALERT', 'FIX'])
  })

  it('keeps Factory executions alert-only and detects the word factory, and nothing that merely contains it', () => {
    expect(FALLBACK_SOURCE_KINDS.find((k) => k.kind === 'FACTORY_RUNS')?.modes).toEqual(['ALERT'])
    expect(detectKind('factory')).toBe('FACTORY_RUNS')
    expect(detectKind(' Factory runs ')).toBe('FACTORY_RUNS')
    expect(detectKind('https://evil.example/factory')).toBeNull()
    expect(detectKind('factory of bugs')).toBeNull()
  })

  it('builds the placeholder from the examples of every kind, falling back on the built-in ones', () => {
    const placeholder = inspectPlaceholder(normalizeSourceKinds([{ kind: 'DATADOG_LOGS' }, { kind: 'JIRA' }]))
    expect(placeholder).toContain('https://app.datadoghq.eu/dashboard/')
    expect(placeholder).toContain('filter=10042')
    expect(placeholder).toContain('project = PROJ AND type = Bug')
    expect(inspectPlaceholder(normalizeSourceKinds([{ kind: 'JIRA', examples: ['mine'] }]))).toBe('mine')
  })

  it('builds the help sentence from the kinds', () => {
    const both = normalizeSourceKinds([{ kind: 'DATADOG_LOGS' }, { kind: 'JIRA' }])
    expect(pasteHelp(both)).toBe('Paste a Datadog dashboard, a Jira filter or a JQL: the type is detected.')
    expect(pasteHelp(normalizeSourceKinds([{ kind: 'DATADOG_LOGS' }]))).toBe(
      'Paste a Datadog dashboard: the type is detected.'
    )
  })

  it('gives the hint of a kind, the one of the service first', () => {
    expect(kindHint({ kind: 'JIRA', inspectHint: 'mine' })).toBe('mine')
    expect(kindHint({ kind: 'DATADOG_LOGS' })).toContain('log widget')
    expect(kindHint(undefined)).toContain('Inspect reads')
  })
})

describe('normalizeInspect', () => {
  it('keeps the kind the service answered, else the one asked, else none', () => {
    expect(normalizeInspect({ origin: { kind: 'JIRA' }, sources: [], ignored: [] }, 'X').origin.kind).toBe('JIRA')
    expect(normalizeInspect({ sources: [] }, 'X').origin.kind).toBe('X')
    expect(normalizeInspect(null).origin.kind).toBeUndefined()
  })
})
