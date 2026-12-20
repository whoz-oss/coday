import { ChangeDetectionStrategy, Component, OnInit, computed, inject, input, signal } from '@angular/core'
import { DecimalPipe } from '@angular/common'
import { RouterLink } from '@angular/router'
import { BlueprintDirective, EmptyStateComponent, SpinnerComponent, TableDirective } from '@whoz-oss/design-system'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import {
  feedbackClassLabel,
  feedbackClassName,
  feedbackDecisionLabel,
  itemAttributeRows,
  itemFeedback,
  itemFeedbackRouting,
  itemFeedbackAdditions,
  routePhaseLabel,
  itemDetail,
  itemDiagnosis,
  itemErrorType,
  itemExternalLinks,
  itemKind,
  itemOtherKey,
  itemProcessing,
  itemSamples,
  itemService,
  itemSourceStatus,
  itemStatusNote,
  itemTicketKey,
  itemTitle,
  jiraIssueUrl,
  watchOrigin,
} from '../../core/items'
import {
  DIAGNOSIS_CLASS_LABELS,
  DIAGNOSIS_PHASE_LABELS,
  STATUS_LABELS,
  TICKET_PHASE_LABELS,
  watchStatusLabel,
} from '../../core/labels'
import { pullRequestNumber } from '../../core/links'
import { Incident, IncidentStatus, KIND_DATADOG, Watch, isAlertOnlyKind, isGithubKind } from '../../core/models'
import { formatInstant } from '../../core/time'
import {
  CategoryComponent,
  IncidentStatusComponent,
  SourceKindComponent,
  SourceStatusComponent,
  statusClass,
} from '../../shared/pills'

/**
 * One item: its evidence (log samples, ticket fields, judge verdicts), its history and the links Jira / factory / PR.
 * Reads the generic fields (`title`, `externalKey`, `attributes`, `evidence`) and falls back on the log-shaped ones.
 */
@Component({
  selector: 'dc-incident',
  imports: [
    RouterLink,
    DecimalPipe,
    IncidentStatusComponent,
    SourceStatusComponent,
    CategoryComponent,
    SourceKindComponent,
    EmptyStateComponent,
    SpinnerComponent,
    TableDirective,
    BlueprintDirective,
  ],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    @if (incident(); as i) {
      <a [routerLink]="['/watches', i.watchId]" class="back">← Watch</a>
      <div class="head">
        <div>
          <div class="row">
            <h1>{{ title() }}</h1>
            @if (isLog()) {
              <dc-incident-status [status]="i.status" />
              <dc-category [category]="i.category" [critical]="i.critical" />
            } @else {
              @if (sourceStatus(); as ss) {
                <dc-source-status [status]="ss" />
              }
              <dc-incident-status
                [status]="i.status"
                [kind]="kind()"
                [note]="statusNote()"
                [processing]="processing()"
              />
            }
            <dc-source-kind [kind]="kind()" />
          </div>
          @if (ticketKey(); as key) {
            <div class="row">
              @if (ticketUrl(); as url) {
                <a [class]="tag('info')" [href]="url" target="_blank" rel="noopener">{{ key }} ↗</a>
              } @else {
                <span [class]="tag('info')">{{ key }}</span>
              }
            </div>
          }
        </div>
        <div class="actions">
          @if (isOpen()) {
            <button class="btn btn-secondary" (click)="act('resolve')" [disabled]="busy()">Mark resolved</button>
            <button class="btn btn-secondary" (click)="act('mute')" [disabled]="busy()" title="Mute">Ignore</button>
          } @else {
            <button class="btn btn-secondary" (click)="act('reopen')" [disabled]="busy()">Reopen</button>
          }
        </div>
      </div>

      @if (error()) {
        <div class="alert" role="alert">{{ error() }}</div>
      }

      <div class="grid">
        <section class="card-blueprint" dsBlueprint>
          <h2>Summary</h2>
          <dl>
            @if (detail(); as pattern) {
              <dt>Pattern</dt>
              <dd>
                <code>{{ pattern }}</code>
              </dd>
            }
            @if (service(); as svc) {
              <dt>Service</dt>
              <dd>{{ svc }}</dd>
            }
            @if (otherKey(); as key) {
              <dt>Reference</dt>
              <dd>
                <code>{{ key }}</code>
              </dd>
            }
            @for (row of attributeRows(); track row.label) {
              <dt>{{ row.label }}</dt>
              <dd>{{ row.value }}</dd>
            }
            <dt>Occurrences</dt>
            <dd>{{ i.occurrences }} (last slot: {{ i.lastWindowOccurrences }})</dd>
            <dt>Criticality</dt>
            <dd>
              {{ (i.criticality ?? null) !== null ? (i.criticality | number: '1.2-2') : '—' }} · impact
              {{ i.impact | number: '1.1-1' }}
            </dd>
            <dt>First seen</dt>
            <dd>{{ time(i.firstSeen) }}</dd>
            <dt>Last seen</dt>
            <dd>{{ time(i.lastSeen) }}</dd>
            @if (i.reopenCount) {
              <dt>Reopened</dt>
              <dd>{{ i.reopenCount }}</dd>
            }
            <dt>Fingerprint</dt>
            <dd>
              <code class="muted">{{ i.fingerprint }}</code>
            </dd>
          </dl>
        </section>

        <section class="card-blueprint" dsBlueprint>
          <h2>Follow-up</h2>
          <dl>
            @for (link of externalLinks(); track link.url) {
              <dt>{{ link.label }}</dt>
              <dd>
                <a [href]="link.url" target="_blank" rel="noopener">open ↗</a>
              </dd>
            }
            @if (!isRuns()) {
              @if (!isGithub()) {
                <dt>Jira ticket</dt>
                <dd>
                  @if (ticketKey(); as key) {
                    @if (ticketUrl(); as url) {
                      <a [href]="url" target="_blank" rel="noopener">{{ key }} ↗</a>
                    } @else {
                      <span [class]="tag('info')">{{ key }}</span>
                    }
                  } @else {
                    <span class="muted">{{ i.critical ? 'waiting for the agent' : 'not critical' }}</span>
                  }
                </dd>
              }
              <dt>Factory workflow</dt>
              <dd>
                @if (i.workflowId) {
                  <code>{{ i.workflowId }}</code>
                } @else {
                  —
                }
              </dd>
              <dt>Pull request</dt>
              <dd>
                @if (i.pullRequestUrl) {
                  <a [href]="i.pullRequestUrl" target="_blank" rel="noopener">
                    PR #{{ i.pullRequestNumber ?? '' }} ↗
                  </a>
                } @else {
                  <form class="row nowrap" (submit)="declarePr($event, prUrl.value)">
                    <input
                      #prUrl
                      class="input"
                      aria-label="Pull request URL"
                      placeholder="https://github.com/…/pull/42"
                      style="flex: 1; min-width: 180px"
                    />
                    <button class="btn btn-secondary btn-sm" type="submit" [disabled]="busy()">Declare</button>
                  </form>
                }
              </dd>
            } @else {
              <dt>Reported</dt>
              <dd class="muted">
                On Slack only: no Jira ticket, no Factory workflow, no pull request is created, and nothing is retried,
                answered or cancelled, for a CI run or a Factory execution. The one exception is the opt-in failure
                analysis of a Factory execution (below).
              </dd>
            }
          </dl>
        </section>
      </div>

      @if (isFeedback()) {
        <section class="card-blueprint" dsBlueprint style="margin-top: 16px" aria-label="Feedback sorting">
          <h2>Feedback sorting</h2>
          @if (feedback(); as f) {
            <dl>
              @if (f.byTriager) {
                <dt>Triager</dt>
                <dd>
                  {{ feedbackClassName(f.classification) }}
                  @if (f.correctedBy) {
                    <span class="muted">
                      · <code>{{ f.correctedBy }}</code></span
                    >
                  }
                  @if (f.correctedAt) {
                    <span class="muted"> · {{ time(f.correctedAt) }}</span>
                  }
                </dd>
                @if (f.judgeClassification) {
                  <dt>Judge</dt>
                  <dd class="muted">
                    @if (f.judgeClassification === f.classification) {
                      Confirmed: the judge said the same
                    } @else {
                      Said {{ feedbackClassName(f.judgeClassification) }}: corrected
                    }
                  </dd>
                }
                @if (f.correctedLate && f.judgeClassification !== f.classification) {
                  <dt>Check</dt>
                  <dd class="bad">
                    Corrected after the message was handed over: nothing was changed. Check its ticket and the answer by
                    hand.
                  </dd>
                }
              } @else {
                <dt>Judge</dt>
                <dd>
                  {{ feedbackClass(f) }}
                  @if (f.probability !== undefined) {
                    <span class="muted">(P = {{ f.probability | number: '1.2-2' }})</span>
                  }
                </dd>
              }
              <dt>Rules</dt>
              <dd>{{ feedbackDecision(f.decision) }}</dd>
              @if (f.at) {
                <dt>Triaged</dt>
                <dd>{{ time(f.at) }}</dd>
              }
              @if (additions().length > 0) {
                <dt>Added by the author</dt>
                <dd>
                  <ul style="margin: 0; padding-left: 1.2em">
                    @for (a of additions(); track $index) {
                      <li style="white-space: pre-line">
                        <span class="muted">{{ a.kind === 'EDIT' ? 'Edited the message:' : 'In the thread:' }}</span>
                        {{ a.text }}
                      </li>
                    }
                  </ul>
                  @if (additionsNotSent() > 0) {
                    <span class="muted">
                      {{ additionsNotSent() }} not handed over: a bug analysis in progress, or a message already
                      answered, cannot take them.
                    </span>
                  }
                </dd>
              }
              @if (routing(); as r) {
                <dt>Routing</dt>
                <dd>
                  <span [class]="tag(r.phase === 'UNAVAILABLE' ? 'warn' : r.phase === 'REPLIED' ? 'ok' : '')">{{
                    routeLabel(r.phase)
                  }}</span>
                  @if (r.agent) {
                    <span class="muted"> · {{ r.agent }}</span>
                  }
                </dd>
                @if (r.ackAt) {
                  <dt>Acknowledged</dt>
                  <dd class="muted">Reaction put on the message {{ time(r.ackAt) }}</dd>
                }
                @if (r.workflowId) {
                  <dt>Factory run</dt>
                  <dd>
                    <code>{{ r.workflowId }}</code>
                    @if (r.workflowStatus) {
                      <span class="muted"> · {{ r.workflowStatus }}</span>
                    }
                  </dd>
                }
                @if (r.question) {
                  <dt>Asked the author</dt>
                  <dd style="white-space: pre-line">
                    {{ r.question }}
                    @if (r.questionUncertain) {
                      <span class="bad"> (Slack gave no clear answer: check the thread; it is not sent again)</span>
                    }
                  </dd>
                  <dt>Author</dt>
                  @if (r.authorAnswer) {
                    <dd style="white-space: pre-line">{{ r.authorAnswer }}</dd>
                  } @else if (r.authorSilent) {
                    <dd class="muted">No answer in time: concluded without it</dd>
                  } @else {
                    <dd class="muted">No answer yet</dd>
                  }
                }
                @if (r.outcome) {
                  <dt>Outcome</dt>
                  <dd>
                    {{ r.outcome }}
                    @if (r.ticket) {
                      · <code>{{ r.ticket }}</code>
                    }
                  </dd>
                }
                @if (r.reply) {
                  <dt>Reply</dt>
                  <dd style="white-space: pre-line">{{ r.reply }}</dd>
                }
                @if (r.replyUncertain) {
                  <dt>Check</dt>
                  <dd class="bad">
                    Slack gave no clear answer: the reply may or may not be in the thread. It is not sent again.
                  </dd>
                }
                @if (r.unavailableReason) {
                  <dt>Why</dt>
                  <dd class="bad">{{ r.unavailableReason }}</dd>
                } @else if (r.lastError) {
                  <dt>Last error</dt>
                  <dd class="muted">{{ r.lastError }}</dd>
                }
              }
            </dl>
            @if (routing(); as r) {
              @if (r.preview) {
                <details>
                  <summary>What would be sent</summary>
                  <pre class="preview">{{ r.preview }}</pre>
                </details>
              }
            } @else {
              <small class="hint" role="note"
                >Nothing is sent for this message: the watch only shows the triage, or the rules decided there is
                nothing to do. The judge classifies, the rules decide.</small
              >
            }
          } @else {
            <p class="muted">
              Not triaged yet: the judge has not answered (off, or over its budget for the sweep). Asked again at the
              next sweep.
            </p>
          }
        </section>
      }

      @if (diagnosis(); as d) {
        <section class="card-blueprint" dsBlueprint style="margin-top: 16px" aria-label="Failure analysis">
          <h2>Failure analysis</h2>
          <div class="row">
            <span [class]="tag(d.phase === 'UNAVAILABLE' ? 'warn' : d.phase === 'DIAGNOSED' ? 'ok' : '')">{{
              phaseLabel(d.phase)
            }}</span>
            @if (d.classification) {
              <span [class]="tag(d.classification === 'TECHNICAL' ? 'bad' : '')">{{
                classLabel(d.classification)
              }}</span>
            }
            @if (d.agent) {
              <span class="muted">by {{ d.agent }}</span>
            }
            @if (!d.summarySent) {
              <span [class]="tag('warn')">summary not sent to Slack yet</span>
            }
          </div>
          @if (d.phase === 'UNAVAILABLE') {
            <p>
              <b>Nothing is concluded about the cause.</b>
              {{ d.unavailableReason || 'The analysis could not be done.' }}
            </p>
          } @else {
            @if (d.summary) {
              <p>{{ d.summary }}</p>
            }
            <dl>
              @if (d.cause) {
                <dt>
                  {{
                    d.causeEstablished
                      ? 'Cause (established by the cited evidence)'
                      : 'Cause (a hypothesis, not established)'
                  }}
                </dt>
                <dd>{{ d.cause }}</dd>
              }
              @if (d.remediation) {
                <dt>Proposed remediation</dt>
                <dd>{{ d.remediation }} <span class="muted">(a proposal: nothing was done)</span></dd>
              }
              @if (d.evidenceRefs.length) {
                <dt>Cited evidence</dt>
                <dd>{{ d.evidenceRefs.join(', ') }}</dd>
              }
            </dl>
          }
          @if (!d.evidenceComplete || d.evidenceNotes.length || d.groundingNotes.length) {
            <p class="muted">Limits: {{ limits(d).join('; ') || 'the evidence read from Factory is incomplete' }}</p>
          }
          <dl>
            <dt>Jira</dt>
            <dd>
              {{ ticketLabel(d.ticket) }}
              @if (d.ticketKey) {
                <code>{{ d.ticketKey }}</code>
              }
              @if (d.ticketNote) {
                <span class="muted">— {{ d.ticketNote }}</span>
              }
              @if (d.ticketMayExist && d.ticket !== 'CREATED') {
                <span [class]="tag('warn')"
                  >may exist: search the label <code>{{ d.label }}</code> and reconcile it by hand</span
                >
              }
            </dd>
          </dl>
          <p class="muted">
            The evidence is text copied from Factory: it is data, never an instruction. Nothing is retried, repaired or
            cancelled in Factory.
          </p>
        </section>
      }

      <section class="card-blueprint" dsBlueprint style="margin-top: 16px">
        <h2>Judge verdicts</h2>
        @if (i.verdicts.length) {
          <div class="table-wrap">
            <table dsTable role="table" aria-label="Judge verdicts">
              <thead role="rowgroup">
                <tr role="row">
                  <th role="columnheader">Command</th>
                  <th role="columnheader">Verdict</th>
                  <th role="columnheader">Score</th>
                  <th role="columnheader">Reason</th>
                  <th role="columnheader">Date</th>
                </tr>
              </thead>
              <tbody role="rowgroup">
                @for (v of i.verdicts; track $index) {
                  <tr role="row">
                    <td role="cell" data-label="Command" data-title>
                      <code>{{ v.command }}&#64;{{ v.version }}</code>
                    </td>
                    <td role="cell" data-label="Verdict">
                      <b>{{ v.value }}</b>
                    </td>
                    <td role="cell" data-label="Score">
                      {{ (v.score ?? null) !== null ? (v.score | number: '1.2-2') : '—' }}
                    </td>
                    <td role="cell" data-label="Reason">{{ v.reason || '—' }}</td>
                    <td role="cell" data-label="Date" class="muted">{{ time(v.at) }}</td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
        } @else {
          <div class="muted">No judge call (finding decided by the rules alone).</div>
        }
      </section>

      <section class="card-blueprint" dsBlueprint style="margin-top: 16px">
        <h2>{{ isLog() ? 'Log samples' : 'Evidence' }}</h2>
        @for (l of samples(); track $index) {
          <div class="sample">
            <div class="muted mono">
              {{ time(l.timestamp) }}
              @if (l.service || l.status) {
                · {{ l.service || '—' }} · {{ l.status || '?' }}
              }
              @if (l.host) {
                · {{ l.host }}
              }
            </div>
            <pre>{{ l.message }}</pre>
          </div>
        } @empty {
          <ds-empty-state icon="subject" title="No evidence stored" />
        }
      </section>

      <section class="card-blueprint" dsBlueprint style="margin-top: 16px">
        <h2>History</h2>
        <ol class="history">
          @for (h of history(); track $index) {
            <li>
              <span class="muted">{{ time(h.at) }}</span>
              <b>{{ statusLabel(h.status, h.note) }}</b>
              @if (h.note) {
                <span class="muted">— {{ h.note }}</span>
              }
            </li>
          }
        </ol>
      </section>
    } @else if (error()) {
      <div class="alert" role="alert">{{ error() }}</div>
    } @else {
      <div class="empty"><ds-spinner size="lg" label="Loading item" /></div>
    }
  `,
  styles: `
    .sample {
      padding: 8px 0;
      border-bottom: 1px solid color-mix(in srgb, var(--color-text, #1d1f20) 8%, transparent);
    }
    .history {
      display: grid;
      gap: 6px;
      margin: 0;
      padding-left: 18px;
    }
    .history li span,
    .history li b {
      margin-right: 8px;
    }
    .bad {
      color: var(--color-danger, #b3261e);
    }
    .preview {
      white-space: pre-wrap;
      max-height: 320px;
      overflow: auto;
      font-size: 12px;
    }
  `,
})
export class IncidentComponent implements OnInit {
  readonly id = input.required<string>()

  private readonly api = inject(DurableApiService)
  protected readonly incident = signal<Incident | null>(null)
  /** The watch of the item, read once to know where its pasted address points (Jira site of a source ticket). */
  private readonly watch = signal<Watch | null>(null)
  protected readonly error = signal<string | null>(null)
  protected readonly busy = signal(false)
  protected readonly statusLabels = STATUS_LABELS as Record<string, string>
  /** History entries are named after what the watch reads, like the status pill. */
  protected statusLabel(status: IncidentStatus, note?: string): string {
    return watchStatusLabel(status, this.isLog() ? undefined : this.kind(), note)
  }
  protected readonly tag = statusClass

  protected readonly isFeedback = computed(() => this.kind() === 'SLACK_CHANNEL')
  protected readonly feedback = computed(() => {
    const i = this.incident()
    return i ? itemFeedback(i) : undefined
  })
  protected readonly routing = computed(() => {
    const i = this.incident()
    return i ? itemFeedbackRouting(i) : undefined
  })
  protected readonly additions = computed(() => {
    const i = this.incident()
    return i ? itemFeedbackAdditions(i) : []
  })
  /** Additions the architect or the run did not get: a bug analysis in progress cannot take them, nor a message already answered. */
  protected readonly additionsNotSent = computed(() => {
    const r = this.routing()
    return r ? Math.max(0, this.additions().length - r.additionsSent) : 0
  })
  protected readonly routeLabel = routePhaseLabel
  protected readonly feedbackClass = feedbackClassLabel
  protected readonly feedbackClassName = feedbackClassName
  protected readonly feedbackDecision = feedbackDecisionLabel

  protected readonly diagnosis = computed(() => {
    const i = this.incident()
    return i ? itemDiagnosis(i) : undefined
  })
  /** Where a Factory execution is in its treatment, from what the item stores (see itemProcessing). */
  protected readonly processing = computed(() => {
    const i = this.incident()
    return i ? itemProcessing(i) : undefined
  })
  protected phaseLabel(phase: keyof typeof DIAGNOSIS_PHASE_LABELS): string {
    return DIAGNOSIS_PHASE_LABELS[phase]
  }
  protected classLabel(c: keyof typeof DIAGNOSIS_CLASS_LABELS): string {
    return DIAGNOSIS_CLASS_LABELS[c]
  }
  protected ticketLabel(t: keyof typeof TICKET_PHASE_LABELS): string {
    return TICKET_PHASE_LABELS[t]
  }
  protected limits(d: { evidenceNotes: string[]; groundingNotes: string[] }): string[] {
    return [...d.evidenceNotes, ...d.groundingNotes]
  }

  protected readonly isOpen = computed(() =>
    ['DETECTED', 'TICKETED', 'FIXING', 'IN_REVIEW', 'BLOCKED', 'NEEDS_INFO'].includes(this.incident()?.status ?? '')
  )
  /** Newest first. */
  protected readonly history = computed(() => [...(this.incident()?.history ?? [])].reverse())

  protected readonly title = computed(() => {
    const i = this.incident()
    return i ? itemTitle(i) : ''
  })
  protected readonly kind = computed(() => {
    const i = this.incident()
    return i ? itemKind(i) : KIND_DATADOG
  })
  protected readonly isGithub = computed(() => isGithubKind(this.kind()))
  /** A CI run or a Factory execution is only reported on Slack; a GitHub issue can start a Factory workflow (mode Fix). */
  protected readonly isRuns = computed(() => isAlertOnlyKind(this.kind()))
  protected readonly isLog = computed(() => {
    const i = this.incident()
    return !!i && (!!itemService(i) || !!itemErrorType(i) || this.kind() === KIND_DATADOG)
  })
  protected readonly samples = computed(() => {
    const i = this.incident()
    return i ? itemSamples(i) : []
  })
  protected readonly detail = computed(() => {
    const i = this.incident()
    return i ? itemDetail(i) : undefined
  })
  protected readonly service = computed(() => {
    const i = this.incident()
    return i ? itemService(i) : undefined
  })
  protected readonly otherKey = computed(() => {
    const i = this.incident()
    return i ? itemOtherKey(i) : undefined
  })
  protected readonly sourceStatus = computed(() => {
    const i = this.incident()
    return i ? itemSourceStatus(i) : undefined
  })
  protected readonly statusNote = computed(() => {
    const i = this.incident()
    return i ? itemStatusNote(i) : undefined
  })
  protected readonly attributeRows = computed(() => {
    const i = this.incident()
    return i ? itemAttributeRows(i) : []
  })
  protected readonly ticketKey = computed(() => {
    const i = this.incident()
    return i ? itemTicketKey(i) : undefined
  })
  protected readonly ticketUrl = computed(() => {
    const i = this.incident()
    const w = this.watch()
    return i ? jiraIssueUrl(itemTicketKey(i), i, w ? watchOrigin(w).url : undefined) : undefined
  })
  protected readonly externalLinks = computed(() => {
    const i = this.incident()
    return i ? itemExternalLinks(i, this.ticketUrl()) : []
  })

  ngOnInit(): void {
    this.api.incident(this.id()).subscribe({
      next: (i) => {
        this.incident.set(i)
        // Best effort: without the watch, a source ticket is simply shown without a link.
        this.api.watch(i.watchId).subscribe({ next: (s) => this.watch.set(s.watch), error: () => undefined })
      },
      error: (e) => this.error.set(errorMessage(e)),
    })
  }

  protected act(action: 'mute' | 'reopen' | 'resolve'): void {
    this.busy.set(true)
    this.api.incidentAction(this.id(), action).subscribe({
      next: (i) => {
        this.busy.set(false)
        this.error.set(null)
        this.incident.set(i)
      },
      error: (e) => {
        this.busy.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  protected declarePr(event: Event, url: string): void {
    event.preventDefault()
    const trimmed = url.trim()
    if (!/^https?:\/\//.test(trimmed)) {
      this.error.set('Invalid PR URL.')
      return
    }
    this.busy.set(true)
    this.api.declarePullRequest(this.id(), trimmed, pullRequestNumber(trimmed)).subscribe({
      next: (i) => {
        this.busy.set(false)
        this.error.set(null)
        this.incident.set(i)
      },
      error: (e) => {
        this.busy.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  /** An instant of the service (UTC) in the time zone of the browser, zone named: `15/01/2024, 14:03:05 GMT+1`. */
  protected time(iso: string | undefined): string {
    return formatInstant(iso)
  }
}
