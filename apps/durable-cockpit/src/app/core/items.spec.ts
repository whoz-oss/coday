import { normalizeInspect, normalizeSourceKinds, FALLBACK_SOURCE_KINDS, fromDatadogInspection } from './inspect'
import {
  feedbackClassLabel,
  feedbackDecisionLabel,
  itemAttributeRows,
  itemFeedback,
  itemFeedbackRouting,
  itemFeedbackAdditions,
  qualityShare,
  routePhaseLabel,
  itemExternalLinks,
  itemHeadline,
  itemReadinessMissing,
  itemReadinessReason,
  itemReadinessVerdict,
  itemSamples,
  itemSourceStatus,
  itemStatusNote,
  itemTicketKey,
  itemTitle,
  jiraIssueUrl,
  watchKind,
  watchOrigin,
} from './items'
import { sourceKindLabel } from './labels'
import { Incident, Watch } from './models'

function item(extra: Partial<Incident> = {}): Incident {
  return {
    id: 'i1',
    watchId: 'w1',
    fingerprint: 'fp',
    category: 'CODE',
    critical: true,
    impact: 0,
    status: 'DETECTED',
    occurrences: 1,
    lastWindowOccurrences: 1,
    firstSeen: '2026-11-01T10:00:00Z',
    lastSeen: '2026-11-01T10:00:00Z',
    verdicts: [],
    history: [],
    reopenCount: 0,
    createdAt: '2026-11-01T10:00:00Z',
    updatedAt: '2026-11-01T10:00:00Z',
    ...extra,
  }
}

function watch(extra: Partial<Watch> = {}): Watch {
  return {
    id: 'w1',
    name: 'w',
    namespaceId: 'ns',
    sources: [],
    schedule: { everyMinutes: 15, days: [] },
    rules: { minOccurrences: 1, criticalServices: [], statuses: [], ignorePatterns: [], criticalScore: 0.7 },
    actions: {
      mode: 'ALERT',
      workflowType: 'bug-fix',
      maxWorkflowsPerSweep: 2,
      maxWorkflowsPerDay: 5,
      stormThreshold: 10,
    },
    status: 'PAUSED',
    createdAt: '2026-11-01T10:00:00Z',
    updatedAt: '2026-11-01T10:00:00Z',
    ...extra,
  }
}

describe('source kinds', () => {
  it('reads names, objects, a wrapped list, and falls back on Datadog alone', () => {
    expect(normalizeSourceKinds(['DATADOG_LOGS', 'JIRA']).map((k) => k.kind)).toEqual(['DATADOG_LOGS', 'JIRA'])
    expect(normalizeSourceKinds({ kinds: [{ kind: 'JIRA', profile: 'TICKET', options: { onlyMine: true } }] })).toEqual(
      [{ kind: 'JIRA', profile: 'TICKET', label: undefined, description: undefined, options: { onlyMine: true } }]
    )
    expect(normalizeSourceKinds(null)).toBe(FALLBACK_SOURCE_KINDS)
    expect(normalizeSourceKinds([])).toBe(FALLBACK_SOURCE_KINDS)
  })

  it('names a known kind and prettifies an unknown one', () => {
    expect(sourceKindLabel('JIRA')).toBe('Jira tickets')
    expect(sourceKindLabel('SOME_NEW_KIND')).toBe('Some new kind')
  })
})

describe('inspect answers', () => {
  it('fills the fields a service leaves out', () => {
    expect(normalizeInspect({ sources: [] }, 'JIRA')).toEqual({ origin: { kind: 'JIRA' }, sources: [], ignored: [] })
  })

  it('shapes the former Datadog answer as the generic one', () => {
    const result = fromDatadogInspection({
      dashboardId: 'abc-def-ghi',
      title: 'API',
      url: 'https://app.datadoghq.eu/dashboard/abc-def-ghi',
      sources: [],
      ignoredWidgets: ['Notes'],
    })
    expect(result.origin).toEqual({
      kind: 'DATADOG_LOGS',
      ref: 'abc-def-ghi',
      title: 'API',
      url: 'https://app.datadoghq.eu/dashboard/abc-def-ghi',
    })
    expect(result.ignored).toEqual(['Notes'])
  })
})

describe('watch documents', () => {
  it('reads the origin from `origin`, else from the former `dashboard` field', () => {
    expect(
      watchOrigin(watch({ origin: { kind: 'JIRA', title: 'Squad filter', url: 'https://acme.atlassian.net/x' } }))
    ).toMatchObject({
      kind: 'JIRA',
      title: 'Squad filter',
    })
    const legacy = watch({ dashboard: { dashboardId: 'abc', title: 'Old', url: 'https://dd/abc' } })
    expect(watchOrigin(legacy)).toMatchObject({ kind: 'DATADOG_LOGS', ref: 'abc', title: 'Old', url: 'https://dd/abc' })
    expect(watchKind(legacy)).toBe('DATADOG_LOGS')
  })
})

describe('item documents', () => {
  it('falls back from the generic fields to the log-shaped ones', () => {
    const logItem = item({
      service: 'api',
      errorType: 'NPE',
      pattern: 'boom',
      samples: [{ timestamp: 't', message: 'm' }],
    })
    expect(itemHeadline(logItem)).toBe('NPE')
    expect(itemTitle(logItem)).toBe('NPE · api')
    expect(itemSamples(logItem)).toHaveLength(1)

    const ticket = item({
      sourceKind: 'JIRA',
      title: 'Login fails',
      externalKey: 'PROJ-1',
      evidence: [{ timestamp: 't', message: 'description' }],
    })
    expect(itemTitle(ticket)).toBe('Login fails')
    expect(itemSamples(ticket)[0]?.message).toBe('description')
    expect(itemTicketKey(ticket)).toBe('PROJ-1')
  })

  it('reads the log fields from attributes when they are not typed', () => {
    const generic = item({ attributes: { service: 'billing', jira_status: 'In Progress', priority: 'High' } })
    expect(itemTitle(generic)).toBe('billing')
    expect(itemAttributeRows(generic)).toEqual([
      { label: 'Jira status', value: 'In Progress' },
      { label: 'Priority', value: 'High' },
    ])
  })

  it('labels the status of a Jira ticket as the ticket status, and keeps the other rows as they are', () => {
    const ticket = item({ sourceKind: 'JIRA', attributes: { status: 'Ready', priority: 'High' } })
    expect(itemAttributeRows(ticket)).toEqual([
      { label: 'Ticket status', value: 'Ready' },
      { label: 'Priority', value: 'High' },
    ])
    // A status that is not a Jira one (log level...) keeps its name.
    expect(itemAttributeRows(item({ attributes: { status: 'error' } }))).toEqual([{ label: 'Status', value: 'error' }])
  })

  it('reads the status of an item in its source, from the attributes first, then from its evidence', () => {
    expect(itemSourceStatus(item({ attributes: { status: 'Ready' } }))).toBe('Ready')
    expect(itemSourceStatus(item({ attributes: { jira_status: 'In Progress' } }))).toBe('In Progress')
    expect(itemSourceStatus(item({ attributes: { state: 'open' } }))).toBe('open')
    expect(itemSourceStatus(item({ attributes: { status: 'Ready', jira_status: 'Old' } }))).toBe('Ready')
    expect(itemSourceStatus(item({ samples: [{ timestamp: 't', message: 'm', status: 'To Do' }] }))).toBe('To Do')
    expect(itemSourceStatus(item({ attributes: { status: '' } }))).toBeUndefined()
    expect(itemSourceStatus(item())).toBeUndefined()
  })

  it('reads what JEV found missing: trimmed non-empty strings of an array, else nothing', () => {
    expect(
      itemReadinessMissing(item({ attributes: { readinessMissing: ['symptom', ' reproduction ', '', '  ', 3, null] } }))
    ).toEqual(['symptom', 'reproduction'])
    expect(itemReadinessMissing(item({ attributes: { readinessMissing: 'symptom' } }))).toEqual([])
    expect(itemReadinessMissing(item({ attributes: {} }))).toEqual([])
    expect(itemReadinessMissing(item())).toEqual([])
  })

  it('reads the readiness verdict from the attribute, else from the latest readiness verdict of the judge', () => {
    expect(itemReadinessVerdict(item({ attributes: { readinessVerdict: 'INCOMPLETE' } }))).toBe('INCOMPLETE')
    const verdict = (command: string, value: string) => ({ command, version: 'jev.1', value, at: 't' })
    expect(
      itemReadinessVerdict(
        item({
          verdicts: [verdict('readiness', 'INCOMPLETE'), verdict('criticality', '0.80'), verdict('readiness', 'READY')],
        })
      )
    ).toBe('READY')
    // The attribute is what the sweep stored last: it wins over the verdict history.
    expect(
      itemReadinessVerdict(
        item({ attributes: { readinessVerdict: 'NOT_A_BUG' }, verdicts: [verdict('readiness', 'READY')] })
      )
    ).toBe('NOT_A_BUG')
    expect(itemReadinessVerdict(item({ verdicts: [verdict('criticality', '0.80')] }))).toBeUndefined()
    expect(itemReadinessVerdict(item())).toBeUndefined()
  })

  it('reads the readiness reason, when the judge gave one', () => {
    expect(itemReadinessReason(item({ attributes: { readinessReason: 'a feature request' } }))).toBe(
      'a feature request'
    )
    expect(itemReadinessReason(item({ attributes: { readinessReason: '' } }))).toBeUndefined()
    expect(itemReadinessReason(item())).toBeUndefined()
  })

  it('leaves the readiness bookkeeping out of the attribute rows', () => {
    const ticket = item({
      sourceKind: 'JIRA',
      attributes: {
        status: 'To Do',
        contentHash: 'abc',
        readinessHash: 'abc',
        commentedHash: 'abc',
        notifiedHash: 'abc',
        readinessVerdict: 'INCOMPLETE',
      },
    })
    expect(itemAttributeRows(ticket)).toEqual([
      { label: 'Ticket status', value: 'To Do' },
      { label: 'Readiness verdict', value: 'INCOMPLETE' },
    ])
  })

  it('gives the reason of the watch status only when the last note says something', () => {
    const history = (status: Incident['status'], note?: string): Incident['history'] => [
      { status: 'TICKETED', at: 't0', note: 'detected' },
      { status, at: 't1', note },
    ]
    expect(itemStatusNote(item({ status: 'MUTED', history: history('MUTED', 'left the source') }))).toBe(
      'left the source'
    )
    expect(itemStatusNote(item({ status: 'MUTED', history: history('MUTED', 'not a bug: feature request') }))).toBe(
      'not a bug: feature request'
    )
    expect(
      itemStatusNote(item({ status: 'NEEDS_INFO', history: history('NEEDS_INFO', 'incomplete: missing reproduction') }))
    ).toBe('incomplete: missing reproduction')
    expect(itemStatusNote(item({ status: 'BLOCKED', history: history('BLOCKED', 'waiting for a human') }))).toBe(
      'waiting for a human'
    )
    // Muted by hand: whatever the note, it is the reason.
    expect(itemStatusNote(item({ status: 'MUTED', history: history('MUTED', 'muted from the cockpit') }))).toBe(
      'muted from the cockpit'
    )
    expect(
      itemStatusNote(
        item({
          status: 'BASELINE',
          history: history('BASELINE', 'baseline: already in the source when the watch started'),
        })
      )
    ).toBe('baseline: already in the source when the watch started')
    // Noise: a note that only repeats the status says nothing more.
    expect(itemStatusNote(item({ status: 'FIXING', history: history('FIXING', 'workflow wf-1') }))).toBeUndefined()
    expect(itemStatusNote(item({ status: 'MUTED', history: history('MUTED') }))).toBeUndefined()
    expect(itemStatusNote(item({ history: [] }))).toBeUndefined()
  })

  it('links a Jira ticket from its links, its URL attribute or the pasted address; none for a created ticket', () => {
    const fromLinks = item({
      sourceKind: 'JIRA',
      externalKey: 'PROJ-1',
      links: [{ url: 'https://acme.atlassian.net/browse/PROJ-1' }],
    })
    expect(jiraIssueUrl('PROJ-1', fromLinks)).toBe('https://acme.atlassian.net/browse/PROJ-1')

    const fromOrigin = item({ sourceKind: 'JIRA', externalKey: 'PROJ-2' })
    expect(jiraIssueUrl('PROJ-2', fromOrigin, 'https://acme.atlassian.net/jira/dashboards/1')).toBe(
      'https://acme.atlassian.net/browse/PROJ-2'
    )
    expect(jiraIssueUrl('PROJ-2', fromOrigin, 'not a url')).toBeUndefined()

    const created = item({ jiraKey: 'OPS-9' })
    expect(jiraIssueUrl('OPS-9', created, 'https://app.datadoghq.eu/dashboard/x')).toBeUndefined()
  })

  it('lists the external links without the ticket and the pull request', () => {
    const links = itemExternalLinks(
      item({
        datadogUrl: 'https://dd/logs',
        pullRequestUrl: 'https://github.com/o/r/pull/1',
        links: {
          jira: 'https://acme.atlassian.net/browse/PROJ-1',
          pr: 'https://github.com/o/r/pull/1',
          doc: 'https://wiki/x',
        },
      }),
      'https://acme.atlassian.net/browse/PROJ-1'
    )
    expect(links.map((l) => l.url)).toEqual(['https://dd/logs', 'https://wiki/x'])
  })
})

describe('feedback triage', () => {
  it('reads the triage of a Slack message, and hides it from the attribute rows', () => {
    const triaged = item({
      sourceKind: 'SLACK_CHANNEL',
      attributes: {
        channel: 'C1',
        feedback: {
          classification: 'BUG',
          confidence: 'LOW',
          probability: 0.42,
          decision: 'TICKET_DOUBTFUL',
          at: '2026-12-19T10:00:00Z',
        },
      },
    })
    const f = itemFeedback(triaged)!
    expect(f.decision).toBe('TICKET_DOUBTFUL')
    expect(feedbackClassLabel(f)).toBe('Bug · low confidence')
    expect(feedbackDecisionLabel('ANSWER')).toBe('Answer the author, no ticket')
    expect(itemAttributeRows(triaged).map((r) => r.label)).toEqual(['Channel'])
  })

  it('reads a triager correction, which wins in the label', () => {
    const f = itemFeedback(
      item({
        attributes: {
          feedback: {
            classification: 'EVOLUTION',
            confidence: 'HIGH',
            decision: 'TICKET',
            classifiedBy: 'HUMAN',
            judgeClassification: 'BUG',
            correctedBy: 'U0123ABCD',
            correctedLate: true,
          },
        },
      })
    )!
    expect(f.byTriager).toBe(true)
    expect(f.judgeClassification).toBe('BUG')
    expect(f.correctedBy).toBe('U0123ABCD')
    expect(f.correctedLate).toBe(true)
    expect(feedbackClassLabel(f)).toBe('Evolution · set by a triager')
  })

  it('is undefined while not triaged, or when the state is unreadable', () => {
    expect(itemFeedback(item({ attributes: {} }))).toBeUndefined()
    expect(
      itemFeedback(item({ attributes: { feedback: { classification: 'SPAM', confidence: 'HIGH', decision: 'MUTE' } } }))
    ).toBeUndefined()
    expect(itemFeedback(item({ attributes: { feedback: 'BUG' } }))).toBeUndefined()
  })
})

describe('feedback routing', () => {
  it('reads where the routing stands, and hides it from the attribute rows', () => {
    const routed = item({
      sourceKind: 'SLACK_CHANNEL',
      attributes: {
        feedbackRouting: {
          task: 'EVOLUTION',
          phase: 'REPLIED',
          caseId: 'c',
          agent: 'Architect',
          outcome: 'EXISTING',
          ticket: 'PROD-42',
          reply: 'See PROD-42',
          replyUncertain: true,
        },
      },
    })
    const r = itemFeedbackRouting(routed)!
    expect(r.ticket).toBe('PROD-42')
    expect(r.replyUncertain).toBe(true)
    expect(routePhaseLabel(r.phase)).toBe('Author answered in the thread')
    expect(itemAttributeRows(routed)).toEqual([])
    expect(
      itemFeedbackRouting(item({ attributes: { feedbackRouting: { task: 'X', phase: 'REPLIED' } } }))
    ).toBeUndefined()
  })

  it('reads the question asked to the author and their answer', () => {
    const r = itemFeedbackRouting(
      item({
        attributes: {
          feedbackRouting: {
            task: 'EVOLUTION',
            phase: 'WAITING_AUTHOR',
            question: 'Which columns?',
            authorSilent: false,
          },
        },
      })
    )!
    expect(r.question).toBe('Which columns?')
    expect(r.authorAnswer).toBeUndefined()
    expect(r.authorSilent).toBe(false)
    expect(routePhaseLabel(r.phase)).toBe("Waiting for the author's answer")
  })

  it('reads the Factory run a bug report started', () => {
    const bug = item({
      attributes: {
        feedbackRouting: {
          task: 'BUG',
          phase: 'WAITING_FACTORY',
          workflowId: 'wf-9',
          workflowStatus: 'running',
          ackAt: '2026-12-19T10:00:00Z',
        },
      },
    })
    const r = itemFeedbackRouting(bug)!
    expect(r.workflowId).toBe('wf-9')
    expect(r.workflowStatus).toBe('running')
    expect(r.ackAt).toBe('2026-12-19T10:00:00Z')
    expect(routePhaseLabel(r.phase)).toBe('With the Factory bug-analysis run')
  })
})

describe('triage quality', () => {
  it('shows the share the judge had right, or a dash while nothing is checked', () => {
    expect(qualityShare(0, 0)).toBe('—')
    expect(qualityShare(3, 2)).toBe('67 %')
  })
})

describe('feedback additions', () => {
  it('reads what the author added, skipping unreadable entries', () => {
    const adds = itemFeedbackAdditions(
      item({
        attributes: {
          feedbackAdditions: {
            entries: [
              { ts: '1.1', kind: 'EDIT', text: 'now with totals', at: '2026-12-19T10:00:00Z' },
              { ts: '1.2', kind: 'REPLY', text: 'on Firefox' },
              { ts: '1.3', kind: 'OTHER', text: 'x' },
            ],
          },
        },
      })
    )
    expect(adds.map((a) => a.kind)).toEqual(['EDIT', 'REPLY'])
    expect(itemFeedbackAdditions(item({ attributes: {} }))).toEqual([])
  })
})
