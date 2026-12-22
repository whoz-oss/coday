import { ChangeDetectionStrategy, Component, computed, inject, input, OnInit, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms'
import { NgTemplateOutlet } from '@angular/common'
import { Router, RouterLink } from '@angular/router'
import { SectionHeaderComponent, TagComponent } from '@whoz-oss/design-system'
import { Subject, debounceTime, distinctUntilChanged, map, of, switchMap } from 'rxjs'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import { FALLBACK_SOURCE_KINDS, inspectPlaceholder, kindHint, kindName, pasteHelp } from '../../core/inspect'
import {
  EMPTY_RUN_OPTIONS,
  GithubRunOptions,
  mergeRunOptions,
  runOptionsError,
  runOptionsOf,
  withRunOptions,
} from '../../core/github'
import { watchOrigin } from '../../core/items'
import { FAILURE_RESPONSE_LABELS, sourceKindIcon } from '../../core/labels'
import { failureAnalysisProblem } from '../../core/failure'
import { factoryScopeInput, isLegacyFactoryActions } from '../../core/factory-scope'
import { splitList, unlisted, workflowChoices } from '../../core/lists'
import {
  advancedSummary,
  alertOnlyNote,
  baselineHint,
  baselineLabel,
  BaselineScope,
  feedbackRoutingNote,
  modeLabel,
  sourceField,
  supervisorHint,
  watchFields,
} from '../../core/watch-fields'
import { NamespaceStore } from '../../core/namespace'
import {
  AgentOption,
  DayOfWeek,
  DEFAULT_READINESS_CRITERIA,
  DetectResult,
  FactoryWorkstreamOption,
  FailureAnalysis,
  FeedbackRoutingMode,
  FailureResponse,
  isAlertOnlyKind,
  isGithubKind,
  KIND_DATADOG,
  KIND_FACTORY_RUNS,
  KIND_GITHUB_ACTIONS,
  KIND_GITHUB_ISSUES,
  KIND_JIRA,
  KIND_SLACK_CHANNEL,
  NamespaceOption,
  ReadinessRules,
  SourceKind,
  SUPERVISOR_INSTRUCTIONS_MAX,
  FEEDBACK_INSTRUCTIONS_MAX,
  SourceKindInfo,
  SupervisorWakeup,
  Watch,
  WatchInput,
  WatchMode,
  WatchOrigin,
  WatchSource,
  WorkflowTypeOption,
} from '../../core/models'

const DAYS: { value: DayOfWeek; label: string }[] = [
  { value: 'MONDAY', label: 'Mon' },
  { value: 'TUESDAY', label: 'Tue' },
  { value: 'WEDNESDAY', label: 'Wed' },
  { value: 'THURSDAY', label: 'Thu' },
  { value: 'FRIDAY', label: 'Fri' },
  { value: 'SATURDAY', label: 'Sat' },
  { value: 'SUNDAY', label: 'Sun' },
]

const INTERVALS = [5, 10, 15, 30, 60, 120, 240, 720, 1440]

/** Log statuses kept by default (Datadog); a ticket source has no such statuses, so its default is "all". */
const LOG_STATUSES = 'error, critical, alert, emergency'
const LOG_MIN_OCCURRENCES = 5

/** Wait after the last keystroke before asking the service which type of source the pasted address is. */
const DETECT_DEBOUNCE_MS = 300

/** Wait after the namespace changed (typed or picked) before listing its agents. */
const AGENTS_DEBOUNCE_MS = 300

/**
 * Create (no id) or edit (route :id) a watch. The type of the source (Jira, Datadog, GitHub...) is chosen explicitly at the
 * top of the form (Jira by default); the pasted address is still detected and may switch it, unless the user clicked a type.
 * Everything that depends on the type (rules defaults, Jira-only fields, editable queries) follows the chosen one.
 */
@Component({
  selector: 'dc-watch-form',
  imports: [ReactiveFormsModule, RouterLink, SectionHeaderComponent, TagComponent, NgTemplateOutlet],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <a class="back" [routerLink]="id() ? ['/watches', id()] : ['/watches']">← {{ id() ? 'Watch' : 'Watches' }}</a>
    <ds-section-header
      class="section"
      [title]="id() ? 'Edit watch' : 'New watch'"
      description="What to watch, how often, which findings are critical and what to do about them."
    >
      <a class="btn btn-secondary" [routerLink]="id() ? ['/watches', id()] : ['/watches']">Cancel</a>
    </ds-section-header>

    @if (error()) {
      <div class="alert" role="alert">{{ error() }}</div>
    }

    <form class="stack" [formGroup]="form" (ngSubmit)="save()">
      <section class="card stack">
        <h2>What to watch</h2>
        @if (!editing()) {
          <div class="stack">
            <div class="choices" role="radiogroup" aria-label="Source type">
              @for (k of kinds(); track k.kind) {
                <button
                  type="button"
                  class="choice"
                  role="radio"
                  [class.on]="kind() === k.kind"
                  [attr.aria-checked]="kind() === k.kind"
                  (click)="selectKind(k.kind)"
                >
                  <span class="material-icons ico" aria-hidden="true">{{ iconOf(k.kind) }}</span>
                  {{ nameOf(k) }}
                </button>
              }
            </div>
            @if (forcedKind()) {
              <div class="row">
                <small class="hint">Type chosen by you: the pasted address does not change it.</small>
                <button type="button" class="link-btn" (click)="autoDetect()">auto-detect from the address</button>
              </div>
            }
          </div>
        }
        @if (!isFactory()) {
          <label class="field">
            {{ sourceLabel() }}
            <div class="row nowrap">
              <textarea
                class="input grow"
                rows="2"
                formControlName="dashboard"
                [placeholder]="sourcePlaceholder()"
                (keydown.control.enter)="inspect()"
              ></textarea>
              @if (isLog()) {
                <button
                  type="button"
                  class="btn btn-secondary"
                  (click)="inspect()"
                  [disabled]="inspecting() || !form.value.dashboard"
                >
                  {{ inspecting() ? 'Reading…' : 'Inspect' }}
                </button>
              }
            </div>
            @if (!forcedKind() && !editing()) {
              <small>{{ help() }}</small>
            }
          </label>
        }

        @if (editing()) {
          <div class="row">
            <span class="muted">Type:</span>
            <ds-tag variant="accent">{{ kindText() }}</ds-tag>
            <small class="hint">The type of a watch cannot be changed: create another watch for another type.</small>
          </div>
        } @else {
          <small class="hint">{{ hint() }}</small>
        }

        @if (isGithub() && kindKnown()) {
          <small class="hint" role="note">
            Read with <b>your</b> <code>GITHUB_TOKEN</code> in AgentOS; nothing is ever written to GitHub.
            @if (isGithubIssues()) {
              Only <b>unassigned</b> issues are taken.
            }
          </small>
        }
        @if (isFactory() && kindKnown()) {
          <small class="hint" role="note">
            Nothing to paste: the configured Factory is read, every run and workflow of the workstreams you may read,
            whoever launched them. durable never starts, retries, answers or cancels anything there.
          </small>
          @if (legacyFactory()) {
            <div class="note" role="note">
              This watch was created before workstream scopes existed: it keeps reading its
              <b>one Factory namespace</b> (set in Advanced) and is never widened by an edit.
            </div>
          } @else {
            <div class="field">
              <label for="wf-workstream">Only this workstream (optional)</label>
              @if (workstreamChoices().length > 0) {
                <select id="wf-workstream" class="input" formControlName="factoryWorkstream">
                  <option value="">All the workstreams I may read</option>
                  @for (w of workstreamChoices(); track w.id) {
                    <option [value]="w.id">{{ w.label }}</option>
                  }
                  @if (unlistedWorkstream(); as current) {
                    <option [value]="current">{{ current }}</option>
                  }
                </select>
              } @else {
                <input
                  id="wf-workstream"
                  class="input"
                  formControlName="factoryWorkstream"
                  placeholder="empty = every workstream I may read (a workstream id, name or namespace id)"
                />
              }
            </div>
          }
          <label class="field">
            Minutes a human wait lasts before it is reported
            <select class="input" formControlName="waitDelay">
              @for (m of waitDelays; track m) {
                <option [ngValue]="m">{{ m }} minutes</option>
              }
            </select>
            <small>
              Counted from Factory's own date when it gives one; else from the first time it was seen (the message then
              says "at least").
            </small>
          </label>
          <fieldset class="stack analysis">
            <legend>When an execution fails</legend>
            <div class="choices" role="radiogroup" aria-label="Failure response">
              @for (r of failureResponses; track r) {
                <label class="choice" [class.on]="form.value.failureResponse === r">
                  <input type="radio" formControlName="failureResponse" [value]="r" />
                  {{ failureLabels[r] }}
                </label>
              }
            </div>
            @if (form.value.failureResponse === 'ALERT_ONLY') {
              <small class="hint"
                >The plain Slack alert only: no analysis and nothing written in Jira (the default).</small
              >
            } @else {
              <small class="hint" role="note">
                An architect agent reads bounded, scrubbed evidence of the failure in an AgentOS case of its own (never
                a Factory run) and Slack gets its summary. Nothing is retried, repaired or cancelled in Factory. A human
                wait keeps the plain alert.
              </small>
              <div class="field">
                <label for="wf-architect-agent">Architect agent</label>
                @if (agents().length > 0) {
                  <select id="wf-architect-agent" class="input" formControlName="architectAgent">
                    <option value="">Select a read-only agent</option>
                    @for (a of agents(); track a.id) {
                      <option [value]="a.name">{{ a.name }}</option>
                    }
                    @if (unlistedArchitect(); as current) {
                      <option [value]="current">{{ current }}</option>
                    }
                  </select>
                } @else {
                  <input
                    id="wf-architect-agent"
                    class="input"
                    formControlName="architectAgent"
                    placeholder="Architect (the service default when empty)"
                  />
                }
                <small>
                  A <b>read-only</b> agent of the watch namespace, with no tool that writes (see agents/Architect.yaml).
                  Its name must be exact and not the beginning of another agent's name: AgentOS picks a mention by
                  prefix.
                </small>
              </div>
              @if (form.value.failureResponse === 'DIAGNOSE_AND_TICKET') {
                <label class="field">
                  Jira project of the technical tickets
                  <input class="input" formControlName="failureJiraProjectKey" placeholder="OPS" />
                  <small>
                    One ticket per failure, only when the architect finds a technical issue backed by cited evidence,
                    created as the watch owner. If its outcome cannot be confirmed no second one is created: Slack says
                    to reconcile it by hand.
                  </small>
                </label>
              }
              @if (failureProblem(); as problem) {
                <small class="bad" role="alert">{{ problem }}</small>
              }
            }
          </fieldset>
        }
        @if (isSlack() && kindKnown()) {
          <fieldset class="stack analysis" aria-label="Feedback routing">
            <legend>What happens to a triaged message</legend>
            <div class="choices" role="radiogroup" aria-label="Feedback routing">
              @for (m of feedbackModes; track m) {
                <label class="choice" [class.on]="form.value.feedbackMode === m">
                  <input type="radio" formControlName="feedbackMode" [value]="m" />
                  {{ feedbackModeLabels[m] }}
                </label>
              }
            </div>
            @if (form.value.feedbackMode === 'OFF') {
              <small class="hint">The triage is only shown here: nothing is sent to anybody (the default).</small>
            } @else {
              <small class="hint" role="note">
                An <b>evolution</b> goes to the architect, who looks for an existing ticket and creates one otherwise; a
                <b>question</b> goes to the architect, who answers it. The author then gets the answer in the thread of
                the message, in its language, once. A <b>bug</b> starts a Factory analysis run, which creates its ticket
                or not; its verdict is answered the same way.
                @if (form.value.feedbackMode === 'SIMULATE') {
                  Simulate: each item shows what would be sent, nothing is sent.
                }
              </small>
              <div class="cols">
                <label class="field">
                  Architect agent
                  <input class="input" formControlName="feedbackAgent" placeholder="the default architect when empty" />
                  <small>Its name must be exact: AgentOS picks a mention by prefix.</small>
                </label>
                <label class="field">
                  Jira project
                  <input
                    class="input"
                    formControlName="feedbackJiraProjectKey"
                    placeholder="PROD (empty = the architect's own)"
                  />
                </label>
              </div>
              <div class="cols">
                <label class="field">
                  Slack integration of the replies
                  <input
                    class="input"
                    formControlName="feedbackSlackIntegration"
                    placeholder="the Admin page's when empty"
                  />
                  <small>Its bot must be in the channel, with <code>chat:write</code>.</small>
                </label>
                <label class="field">
                  Bug analysis workflow
                  <input class="input" formControlName="feedbackBugWorkflowType" placeholder="bug-analysis" />
                  <small>Its last agent message must be the JSON verdict.</small>
                </label>
              </div>
              <div class="cols">
                <label class="field">
                  Messages handed over per day
                  <input class="input" type="number" min="0" max="500" formControlName="feedbackMaxPerDay" />
                </label>
              </div>
              <div class="cols">
                <label class="field">
                  Acknowledge with the reaction
                  <input class="input" formControlName="feedbackAckReaction" placeholder="none" />
                  <small>
                    Emoji name put on a message once durable takes it in charge (e.g. <code>eyes</code>), so its author
                    knows it was read; empty = none. Needs <code>reactions:write</code>.
                  </small>
                </label>
              </div>
              <div class="cols">
                <label class="check">
                  <input type="checkbox" formControlName="feedbackAskAuthor" />
                  May ask the author one question in the thread
                  <small
                    >When the architect or the bug-analysis run cannot conclude without them; asked once, then it
                    concludes.</small
                  >
                </label>
                @if (form.value.feedbackAskAuthor) {
                  <label class="field">
                    Hours the author has to answer
                    <input class="input" type="number" min="1" max="336" formControlName="feedbackInfoWaitHours" />
                  </label>
                }
              </div>
            }
            <div class="cols">
              <label class="field">
                Triagers
                <input class="input" formControlName="feedbackTriagers" placeholder="U0123ABCD, U0456EFGH" />
                <small>
                  Slack member ids (profile, ⋮, Copy member ID). Their reaction on a message corrects its triage:
                  <code>:bug:</code> bug, <code>:bulb:</code> evolution, <code>:question:</code> question,
                  <code>:x:</code> not feedback. The judge learns from their corrections. Read in every mode.
                </small>
              </label>
              <label class="field">
                Remember the corrections in
                <input
                  class="input"
                  formControlName="feedbackMemoryIntegration"
                  placeholder="nowhere (e.g. CODAY_MEMORY)"
                />
                <small>
                  The coday-memory integration of the watch owner: each correction becomes a memory of the namespace,
                  given to the judge for like messages of every feedback watch there, and seen by the owner's agents.
                </small>
              </label>
              @if (form.value.feedbackMode === 'ON') {
                <label class="field">
                  Wait for the triagers (minutes)
                  <input class="input" type="number" min="0" max="1440" formControlName="feedbackHoldMinutes" />
                  <small
                    >A message nobody corrected is handed over this long after it was posted; 0 = at once. Only with
                    triagers.</small
                  >
                </label>
              }
            </div>
          </fieldset>
        }
        @if (isRuns()) {
          <div class="cols" aria-label="Workflow run filters">
            <label class="field">
              Workflow
              <input class="input" formControlName="runWorkflow" placeholder="ci.yml (empty = every workflow)" />
            </label>
            <label class="field">
              Branch
              <input class="input" formControlName="runBranch" placeholder="main (empty = every branch)" />
            </label>
            <label class="field">
              Event
              <input class="input" formControlName="runEvent" placeholder="push, schedule… (empty = every event)" />
            </label>
            <label class="field">
              Actor
              <input class="input" formControlName="runActor" placeholder="login (empty = anybody)" />
            </label>
          </div>
          @if (runOptionsProblem(); as problem) {
            <small class="bad" role="alert">{{ problem }}</small>
          }
        }
        @if (fields().ticketStatuses) {
          <label class="field">
            Jira statuses to watch (optional)
            <input
              class="input"
              formControlName="statuses"
              placeholder="empty = all non-Done tickets (or e.g. Ready, To Do)"
            />
            <small>A ticket in a "Ready" status skips JEV and starts at once in mode Fix.</small>
          </label>
        }
      </section>

      @if ((isLog() || sources().length > 1) && (origin() || sources().length > 0)) {
        <section class="card stack">
          <h2>Sources found</h2>
          @if (originTitle() || originUrl()) {
            <div class="row">
              @if (originTitle()) {
                <b>{{ originTitle() }}</b>
              }
              @if (originUrl()) {
                <a [href]="originUrl()" target="_blank" rel="noopener">open ↗</a>
              }
            </div>
          }
          @if (sources().length > 0) {
            <div class="sources">
              @for (s of sources(); track s.id) {
                <div class="source" [class.off]="!selected().has(s.id)">
                  <input
                    type="checkbox"
                    [checked]="selected().has(s.id)"
                    [attr.aria-label]="'Watch ' + s.title"
                    (change)="toggleSource(s.id)"
                  />
                  <div class="source-body">
                    <b>{{ s.title }}</b>
                    @if (queryEditable()) {
                      <label class="field">
                        <span class="muted">{{ queryLabel() }}</span>
                        <textarea
                          class="input mono"
                          rows="2"
                          [value]="s.query"
                          (input)="setQuery(s.id, $any($event.target).value)"
                        ></textarea>
                      </label>
                    } @else {
                      <code>{{ s.query || '*' }}</code>
                    }
                  </div>
                </div>
              }
            </div>
            @if (selected().size === 0) {
              <small class="bad">Select at least one source.</small>
            }
          }
          @if (ignored().length > 0) {
            <small class="muted">Ignored ({{ ignoredReason() }}): {{ ignored().join(', ') }}</small>
          }
        </section>
      }

      <section class="card stack">
        <h2>What durable does</h2>
        @if (fields().modeQuestion) {
          <div class="field">
            <span>What should durable do with what it finds?</span>
            <div class="choices" role="radiogroup" aria-label="Mode">
              @for (m of availableModes(); track m) {
                <label class="choice" [class.on]="form.value.mode === m">
                  <input type="radio" formControlName="mode" [value]="m" />
                  {{ modeText(m) }}
                </label>
              }
            </div>
          </div>
        } @else if (alertNote()) {
          <small class="hint" role="note">{{ alertNote() }}</small>
        }

        @if (fields().logRules) {
          <h3 title="Log rules">Which findings count</h3>
          <div class="cols">
            <label class="field">
              Minimum occurrences per slot
              <input class="input" type="number" min="1" formControlName="minOccurrences" />
            </label>
            <label class="field">
              Criticality threshold (0–1)
              <input class="input" type="number" min="0" max="1" step="0.05" formControlName="criticalScore" />
              <small>The judge's score from which a finding is critical.</small>
            </label>
            <label class="field">
              Log levels kept
              <input class="input" formControlName="statuses" placeholder="error, critical" />
            </label>
            <label class="field">
              Always-critical services
              <input class="input" formControlName="criticalServices" placeholder="payment-api, auth" />
            </label>
          </div>
        }

        @if (fields().readiness) {
          <label class="check">
            <input type="checkbox" formControlName="readinessEnabled" />
            <span>
              <b>Check that each {{ itemWord() }} is complete before acting (JEV)</b>
              <small class="hint">
                An incomplete {{ itemWord() }} stays in "Needs info" and is told on Slack with what it lacks.
              </small>
            </span>
          </label>
          @if (form.value.readinessEnabled) {
            <div class="criteria" role="group" aria-label="JEV criteria">
              <span class="muted">JEV checks that the {{ itemWord() }} provides:</span>
              <ul class="criteria-list">
                @for (c of readinessCriteria(); track c.id) {
                  <li>
                    <code>{{ c.id }}</code>
                    <span [class]="c.required === false ? 'muted' : ''">{{ c.description || c.id }}</span>
                    <ds-tag [variant]="c.required === false ? 'neutral' : 'accent'">{{
                      c.required === false ? 'optional' : 'required'
                    }}</ds-tag>
                  </li>
                }
              </ul>
            </div>
          }
        }

        @if (isFactory() && kindKnown()) {
          <label class="field">
            Report a human wait after
            <select class="input" formControlName="waitDelay">
              @for (m of waitDelays; track m) {
                <option [ngValue]="m">{{ m }} minutes</option>
              }
            </select>
          </label>
          <fieldset class="stack analysis">
            <legend>When an execution fails</legend>
            <div class="choices" role="radiogroup" aria-label="Failure response">
              @for (r of failureResponses; track r) {
                <label class="choice" [class.on]="form.value.failureResponse === r">
                  <input type="radio" formControlName="failureResponse" [value]="r" />
                  {{ failureLabels[r] }}
                </label>
              }
            </div>
            @if (form.value.failureResponse !== 'ALERT_ONLY') {
              <div class="cols">
                <div class="field">
                  <label for="wf-architect-agent">Architect agent</label>
                  @if (agents().length > 0) {
                    <select id="wf-architect-agent" class="input" formControlName="architectAgent">
                      <option value="">Select a read-only agent</option>
                      @for (a of agents(); track a.id) {
                        <option [value]="a.name">{{ a.name }}</option>
                      }
                      @if (unlistedArchitect(); as current) {
                        <option [value]="current">{{ current }}</option>
                      }
                    </select>
                  } @else {
                    <input
                      id="wf-architect-agent"
                      class="input"
                      formControlName="architectAgent"
                      placeholder="Architect (the service default when empty)"
                    />
                  }
                  <small
                    >A <b>read-only</b> agent of the namespace, exact name. It analyses in a case of its own; Slack gets
                    its summary. Nothing is repaired in Factory.</small
                  >
                </div>
                @if (form.value.failureResponse === 'DIAGNOSE_AND_TICKET') {
                  <label class="field">
                    Jira project of the technical tickets
                    <input class="input" formControlName="failureJiraProjectKey" placeholder="OPS" />
                  </label>
                }
              </div>
            }
            @if (failureProblem(); as problem) {
              <small class="bad" role="alert">{{ problem }}</small>
            }
          </fieldset>
        }

        @if (isRuns()) {
          <label class="check">
            <input type="checkbox" formControlName="runNotifySuccess" />
            <span>
              <b>Also tell about a run that succeeds at its first attempt</b>
              <small class="hint">A failure is always told once per attempt; a success after a rerun too.</small>
            </span>
          </label>
        }

        @if (isSlack() && kindKnown()) {
          <fieldset class="stack analysis" aria-label="Feedback routing">
            <legend title="Feedback routing">What happens to a message</legend>
            <div class="choices" role="radiogroup" aria-label="Feedback routing">
              @for (m of feedbackModes; track m) {
                <label class="choice" [class.on]="form.value.feedbackMode === m">
                  <input type="radio" formControlName="feedbackMode" [value]="m" />
                  {{ feedbackModeLabels[m] }}
                </label>
              }
            </div>
            @if (form.value.feedbackMode === 'OFF') {
              <small class="hint">The sorting is only shown here: nothing is sent to anybody.</small>
            } @else {
              <small class="hint" role="note">
                An evolution or a question goes to the architect (it finds or creates the ticket, or answers); a bug
                starts a Factory analysis run. The author gets the answer in the thread, once.
                @if (form.value.feedbackMode === 'SIMULATE') {
                  Simulate: each finding shows what would be sent, nothing is sent.
                }
              </small>
              <div class="cols">
                <label class="field">
                  Architect agent
                  <input class="input" formControlName="feedbackAgent" placeholder="the default architect when empty" />
                  <small>Exact name; it must be able to search and create Jira tickets.</small>
                </label>
                <label class="field">
                  Jira project
                  <input
                    class="input"
                    formControlName="feedbackJiraProjectKey"
                    placeholder="PROD (empty = the architect's own)"
                  />
                </label>
              </div>
              <label class="check">
                <input type="checkbox" formControlName="feedbackAskAuthor" />
                <span>
                  <b>May ask the author one question in the thread</b>
                  <small class="hint">When the architect or the analysis run cannot conclude without them.</small>
                </span>
              </label>
            }
            <label class="field">
              Triagers
              <input class="input" formControlName="feedbackTriagers" placeholder="U0123ABCD, U0456EFGH" />
              <small>
                Slack member ids. Their reaction corrects the triage: <code>:bug:</code> bug,
                <code>:bulb:</code> evolution, <code>:question:</code> question, <code>:x:</code> not feedback.
              </small>
            </label>
          </fieldset>
        }

        @if (fields().jiraProject) {
          <label class="field">
            Jira project of the tickets
            <input class="input" formControlName="jiraProjectKey" placeholder="PROJ" />
          </label>
        }

        @if (fields().factoryRun) {
          <h3>The Factory fix</h3>
          <div class="cols">
            <div class="field">
              <label for="wf-workflow-type">Factory workflow</label>
              @if (workflowOptions().length > 0) {
                <select id="wf-workflow-type" class="input" formControlName="workflowType">
                  @for (w of workflowOptions(); track w.id) {
                    <option [value]="w.id">{{ w.label }}</option>
                  }
                  @if (unlistedWorkflowType(); as current) {
                    <option [value]="current">{{ current }}</option>
                  }
                </select>
              } @else {
                <input id="wf-workflow-type" class="input" formControlName="workflowType" placeholder="bug-fix" />
              }
            </div>
            <div class="field">
              <label for="wf-factory-namespace">Runs created in</label>
              @if (namespaces().length > 0) {
                <select id="wf-factory-namespace" class="input" formControlName="factoryNamespaceId">
                  <option value="">The watch's namespace</option>
                  @for (ns of namespaces(); track ns.id) {
                    <option [value]="ns.id">{{ ns.name }}</option>
                  }
                  @if (unlistedFactoryNamespace(); as current) {
                    <option [value]="current">{{ current }}</option>
                  }
                </select>
              } @else {
                <input
                  id="wf-factory-namespace"
                  class="input"
                  formControlName="factoryNamespaceId"
                  placeholder="default: the watch namespace"
                />
              }
              <small>Needs a Git repository, the Bug* agents and a Factory workstream mapped to it.</small>
            </div>
          </div>
          @if (fields().transitions) {
            <div class="cols">
              <label class="field">
                Move the ticket when the run starts
                <input class="input" formControlName="onStart" placeholder="In Progress (empty = leave it)" />
              </label>
              <label class="field">
                Move the ticket when the PR is open
                <input
                  class="input"
                  formControlName="onPullRequest"
                  placeholder="Technical Review (empty = leave it)"
                />
              </label>
            </div>
          }
        }

        @if (!isSlack()) {
          <ng-container [ngTemplateOutlet]="tellBlock" />
        }
      </section>

      @if (!isSlack()) {
        <section class="card stack">
          <h2>Supervisor</h2>
          <ng-container [ngTemplateOutlet]="supervisorBlock" />
        </section>
      }

      @if (!isSlack()) {
        <section class="card stack">
          <h2>Name and schedule</h2>
          <ng-container [ngTemplateOutlet]="nameBlock" />
        </section>
      }

      <details class="card stack advanced">
        <summary>
          <b>Advanced</b> <span class="muted">{{ advanced() }}</span>
        </summary>
        @if (isSlack() && kindKnown()) {
          <h3>Name and schedule</h3>
          <ng-container [ngTemplateOutlet]="nameBlock" />
          <ng-container [ngTemplateOutlet]="slackRouting" />
          <ng-container [ngTemplateOutlet]="tellBlock" />
          <h3>Supervisor</h3>
          <ng-container [ngTemplateOutlet]="supervisorBlock" />
          <h3>Scheduler and limits</h3>
        }
        <div class="cols">
          <div class="field">
            <label for="wf-agent">Scheduler agent</label>
            @if (agents().length > 0) {
              <select id="wf-agent" class="input" formControlName="agentConfigId">
                <option value="">Default scheduler agent (Durablay)</option>
                @for (a of agents(); track a.id) {
                  <option [value]="a.id">{{ a.name }}</option>
                }
                @if (unlistedAgent(); as current) {
                  <option [value]="current">{{ current }}</option>
                }
              </select>
            } @else {
              <input id="wf-agent" class="input" formControlName="agentConfigId" placeholder="default: Durablay" />
            }
          </div>
          @if (isFactory() && legacyFactory()) {
            <label class="field">
              Factory namespace read (this watch only)
              <input class="input" formControlName="factoryNamespaceId" />
            </label>
          }
          @if (fields().factoryRun) {
            <label class="field">
              Factory runs per check at most
              <input class="input" type="number" min="0" formControlName="maxWorkflowsPerSweep" />
            </label>
            <label class="field">
              Factory runs per day at most
              <input class="input" type="number" min="0" formControlName="maxWorkflowsPerDay" />
            </label>
          }
          @if (fields().stormThreshold) {
            <label class="field">
              <span title="Storm threshold">Too many at once</span>
              <input class="input" type="number" min="1" formControlName="stormThreshold" />
              <small>Above N new critical findings in one check: a single alert, no action.</small>
            </label>
          }
        </div>
        @if (fields().logRules) {
          <label class="field">
            Ignored patterns (one regular expression per line)
            <textarea
              class="input"
              rows="3"
              formControlName="ignorePatterns"
              placeholder="Broken pipe&#10;^healthcheck"
            ></textarea>
          </label>
        }
        @if (fields().baseline; as scope) {
          <label class="check">
            <input type="checkbox" formControlName="baseline" />
            <span>
              <b title="Baseline">{{ baselineLabelOf(scope) }}</b>
              <small class="hint">{{ baselineHintOf(scope) }}</small>
            </span>
          </label>
        }
        @if (isSlack() && kindKnown()) {
          <h3>Feedback limits and integrations</h3>
          <div class="cols">
            <label class="field">
              Messages handed over per day
              <input class="input" type="number" min="0" max="500" formControlName="feedbackMaxPerDay" />
            </label>
            <label class="field">
              Wait for the sorters (minutes)
              <input class="input" type="number" min="0" max="1440" formControlName="feedbackHoldMinutes" />
              <small>When live, before an uncorrected message goes; 0 = at once.</small>
            </label>
            <label class="field">
              Hours the author has to answer
              <input class="input" type="number" min="1" max="336" formControlName="feedbackInfoWaitHours" />
            </label>
            <label class="field">
              Acknowledge with the reaction
              <input class="input" formControlName="feedbackAckReaction" placeholder="none" />
              <small>Emoji name (e.g. <code>eyes</code>); empty = none.</small>
            </label>
            <label class="field">
              Bug analysis workflow
              <input class="input" formControlName="feedbackBugWorkflowType" placeholder="bug-analysis" />
            </label>
            <label class="field">
              Slack integration of the replies
              <input
                class="input"
                formControlName="feedbackSlackIntegration"
                placeholder="the Admin page's when empty"
              />
            </label>
            <label class="field">
              Remember the corrections in
              <input
                class="input"
                formControlName="feedbackMemoryIntegration"
                placeholder="nowhere (e.g. CODAY_MEMORY)"
              />
              <small>The owner's coday-memory integration: corrections become precedents for the judge.</small>
            </label>
          </div>
        }
      </details>

      <ng-template #slackRouting>
        <fieldset class="stack analysis" aria-label="Feedback routing">
          <legend title="Feedback routing">What happens to a message</legend>
          <div class="choices" role="radiogroup" aria-label="Feedback routing">
            @for (m of feedbackModes; track m) {
              <label class="choice" [class.on]="form.value.feedbackMode === m">
                <input type="radio" formControlName="feedbackMode" [value]="m" />
                {{ feedbackModeLabels[m] }}
              </label>
            }
          </div>
          @if (form.value.feedbackMode === 'OFF') {
            <small class="hint">The sorting is only shown here: nothing is sent to anybody.</small>
          } @else {
            <small class="hint" role="note">
              An evolution or a question goes to the architect (it finds or creates the ticket, or answers); a bug
              starts a Factory analysis run. The author gets the answer in the thread, once.
              @if (form.value.feedbackMode === 'SIMULATE') {
                Preview: each message shows what would be answered, nothing is sent.
              }
            </small>
            <div class="cols">
              <label class="field">
                Architect agent
                <input class="input" formControlName="feedbackAgent" placeholder="the default architect when empty" />
                <small>Exact name; it must be able to search and create Jira tickets.</small>
              </label>
              <label class="field">
                Jira project
                <input
                  class="input"
                  formControlName="feedbackJiraProjectKey"
                  placeholder="PROD (empty = the architect's own)"
                />
              </label>
            </div>
            <label class="check">
              <input type="checkbox" formControlName="feedbackAskAuthor" />
              <span>
                <b>May ask the author one question in the thread</b>
                <small class="hint">When the architect or the analysis run cannot conclude without them.</small>
              </span>
            </label>
          }
          <label class="field">
            Triagers
            <input class="input" formControlName="feedbackTriagers" placeholder="U0123ABCD, U0456EFGH" />
            <small>
              Slack member ids. Their reaction corrects the sorting: <code>:bug:</code> bug,
              <code>:bulb:</code> evolution, <code>:question:</code> question, <code>:x:</code> not feedback.
            </small>
          </label>
        </fieldset>
      </ng-template>
      <ng-template #tellBlock>
        <h3>Where durable tells you</h3>
        <div class="cols">
          <label class="field">
            Slack channel
            <input class="input" formControlName="slackChannel" placeholder="#alerts-prod" />
          </label>
          <label class="field">
            Slack user to mention
            <input class="input" formControlName="notifyUser" placeholder="U0123456789 (optional)" />
          </label>
        </div>
      </ng-template>
      <ng-template #supervisorBlock>
        <label class="field">
          What should the Supervisor do with the results?
          <textarea
            class="input"
            rows="4"
            formControlName="supervisorInstructions"
            [attr.maxlength]="instructionsMax"
            [placeholder]="instructionsPlaceholder()"
          ></textarea>
          <small>
            Sent with each review of this watch. It guides the agent; it never lifts its safety rules nor what durable
            decides. {{ form.controls.supervisorInstructions.value.length }} / {{ instructionsMax }}
          </small>
        </label>
        <div class="cols">
          <label class="field">
            <span title="Supervisor wake-up">When the Supervisor looks</span>
            <select class="input" formControlName="supervisorWakeup">
              <option value="ON_ACTIVITY">When something new happens</option>
              <option value="EVERY_SWEEP">After every check</option>
              <option value="ON_FAILURE">Only when a Factory run fails</option>
            </select>
          </label>
          @if (fields().holdMultiReady) {
            <label class="field check-field">
              <span class="row">
                <input type="checkbox" formControlName="holdMultiReadyForSupervisor" />
                Let it order several Ready {{ itemWord() }}s
              </span>
              <small>When 2+ arrive together, no run starts before the Supervisor sequences them.</small>
            </label>
          }
        </div>
        @if (wakeupHint(); as hint) {
          <small class="bad" role="alert">{{ hint }}</small>
        }
      </ng-template>
      <ng-template #nameBlock>
        <div class="cols">
          <label class="field">
            Name
            <input
              class="input"
              formControlName="name"
              [placeholder]="isSlack() ? 'named after the channel when empty' : 'API prod – errors'"
            />
          </label>
          <div class="field">
            <label for="wf-namespace">AgentOS namespace</label>
            @if (namespaces().length > 0) {
              <select id="wf-namespace" class="input" formControlName="namespaceId">
                @for (ns of namespaces(); track ns.id) {
                  <option [value]="ns.id">{{ ns.name }}</option>
                }
                @if (unlistedNamespace(); as current) {
                  <option [value]="current">{{ current }}</option>
                }
              </select>
            } @else {
              <input id="wf-namespace" class="input" formControlName="namespaceId" placeholder="Namespace id (UUID)" />
            }
            <small>Its <a routerLink="/connections">connections</a> read the source; it hosts the schedule.</small>
          </div>
          <label class="field">
            <span title="Sweep interval">Check every</span>
            <select class="input" formControlName="everyMinutes">
              @for (m of intervals; track m) {
                <option [ngValue]="m">{{ intervalLabel(m) }}</option>
              }
            </select>
          </label>
          <div class="field">
            Days
            <div class="row">
              @for (d of days; track d.value) {
                <label class="choice small" [class.on]="dayOn(d.value)">
                  <input type="checkbox" [checked]="dayOn(d.value)" (change)="toggleDay(d.value)" />
                  {{ d.label }}
                </label>
              }
            </div>
            <small>None selected = every day.</small>
          </div>
        </div>
      </ng-template>

      <div class="row">
        <button class="btn btn-primary" type="submit" [disabled]="!canSave()">
          {{ saving() ? 'Saving…' : id() ? 'Save' : 'Create (paused)' }}
        </button>
        @if (!id()) {
          <span class="muted">The watch is created paused; Start creates its AgentOS ScheduledPrompt.</span>
        }
      </div>
    </form>
  `,
  styles: `
    .cols .field.wide {
      grid-column: 1 / -1;
    }
    .cols {
      align-items: start;
      display: grid;
      gap: 16px;
      grid-template-columns: repeat(auto-fill, minmax(min(240px, 100%), 1fr));
    }
    .grow {
      flex: 1;
      min-width: 0;
    }
    .row.nowrap {
      align-items: flex-start;
    }
    .forced {
      width: auto;
      max-width: 100%;
    }
    .link-btn {
      appearance: none;
      padding: 0;
      border: 0;
      background: none;
      color: var(--color-link, #416180);
      font: inherit;
      font-size: 13px;
      text-decoration: underline;
      text-underline-offset: 3px;
      cursor: pointer;
    }
    .link-btn:hover {
      color: var(--color-accent-700, #416180);
    }
    .sources {
      display: grid;
      gap: 8px;
    }
    .source {
      display: flex;
      gap: 10px;
      align-items: flex-start;
      padding: 10px 12px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      border-radius: var(--radius-md, 0);
    }
    .source.off {
      opacity: 0.6;
    }
    .source input[type='checkbox'] {
      margin-top: 3px;
    }
    .source-body {
      display: grid;
      flex: 1;
      gap: 4px;
      min-width: 0;
    }
    .source-body code {
      overflow-wrap: anywhere;
    }
    .check {
      display: flex;
      gap: 10px;
      align-items: flex-start;
      cursor: pointer;
    }
    .check input {
      margin-top: 4px;
    }
    .check span {
      display: grid;
      gap: 2px;
    }
    .criteria {
      display: grid;
      gap: 6px;
      padding: 10px 12px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      border-radius: var(--radius-md, 0);
    }
    .criteria-list {
      display: grid;
      gap: 6px;
      margin: 0;
      padding: 0;
      list-style: none;
    }
    .criteria-list li {
      display: flex;
      gap: 8px;
      align-items: center;
      flex-wrap: wrap;
    }
    .choices {
      display: flex;
      gap: 8px;
      flex-wrap: wrap;
    }
    .choice {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      min-height: 34px;
      padding: 0 12px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      border-radius: var(--radius-pill, 0);
      background: none;
      color: inherit;
      font: inherit;
      font-weight: 500;
      cursor: pointer;
      transition:
        background 0.15s ease,
        border-color 0.15s ease;
    }
    .choice.small {
      min-height: 28px;
      padding: 0 10px;
      font-size: 13px;
    }
    .choice:hover {
      background: var(--color-bg-hover, rgba(29, 31, 32, 0.06));
    }
    .choice.on {
      border-color: var(--color-accent, #5980a6);
      background: var(--color-accent-100, #eef6ff);
      color: var(--color-accent-800, #2c455d);
    }
    .advanced > summary {
      display: flex;
      gap: 10px;
      align-items: baseline;
      flex-wrap: wrap;
      cursor: pointer;
    }
    .advanced:not([open]) > :not(summary) {
      display: none;
    }
    h3 {
      margin: 4px 0 0;
      font-size: 14px;
    }
  `,
})
export class WatchFormComponent implements OnInit {
  /** Route parameter, absent on /watches/new. */
  readonly id = input<string>()

  private readonly api = inject(DurableApiService)
  private readonly router = inject(Router)
  private readonly fb = inject(FormBuilder)
  private readonly namespaceStore = inject(NamespaceStore)

  protected readonly days = DAYS
  protected intervals = INTERVALS
  protected readonly modes: WatchMode[] = ['ALERT', 'TICKET', 'FIX']
  protected readonly failureResponses: FailureResponse[] = ['ALERT_ONLY', 'DIAGNOSE', 'DIAGNOSE_AND_TICKET']
  protected readonly failureLabels = FAILURE_RESPONSE_LABELS

  protected readonly instructionsMax = SUPERVISOR_INSTRUCTIONS_MAX
  protected readonly form = this.fb.nonNullable.group({
    /** The pasted address or query, whatever its type. */
    dashboard: ['', Validators.required],
    // Required, except for a Slack watch (named after its channel): see canSave.
    name: [''],
    namespaceId: [this.namespaceStore.namespaceId() || 'default', Validators.required],
    agentConfigId: [''],
    everyMinutes: [15],
    minOccurrences: [LOG_MIN_OCCURRENCES, [Validators.required, Validators.min(1)]],
    criticalScore: [0.7, [Validators.required, Validators.min(0), Validators.max(1)]],
    statuses: [LOG_STATUSES],
    criticalServices: [''],
    ignorePatterns: [''],
    mode: ['ALERT' as WatchMode],
    slackChannel: [''],
    notifyUser: [''],
    jiraProjectKey: [''],
    workflowType: ['bug-fix'],
    factoryNamespaceId: [''],
    // Factory executions: the OPTIONAL monitoring filter (one workstream). Empty = every workstream the owner may read.
    factoryWorkstream: [''],
    maxWorkflowsPerSweep: [2],
    maxWorkflowsPerDay: [5],
    stormThreshold: [10],
    supervisorWakeup: ['ON_ACTIVITY' as SupervisorWakeup],
    holdMultiReadyForSupervisor: [true],
    supervisorInstructions: ['', Validators.maxLength(SUPERVISOR_INSTRUCTIONS_MAX)],
    onStart: [''],
    onPullRequest: [''],
    // JEV readiness analysis (Jira, GitHub issues), and the opt-in baseline: whether what is already there at the first check (tickets, issues,
    // failed Factory executions) is left alone. Off by default for every kind that shows it.
    readinessEnabled: [true],
    baseline: [false],
    // GitHub Actions run filters (kind GITHUB_ACTIONS): empty = no filter.
    runWorkflow: [''],
    runBranch: [''],
    runEvent: [''],
    runActor: [''],
    runNotifySuccess: [false],
    // Factory executions (kind FACTORY_RUNS): minutes a human wait lasts before it is reported.
    waitDelay: [10],
    // Factory executions: what a FAILED execution triggers beyond the plain alert (off by default).
    failureResponse: ['ALERT_ONLY' as FailureResponse],
    architectAgent: [''],
    failureJiraProjectKey: [''],
    // Slack feedback channels: what happens to a triaged message (off by default).
    // A new Slack watch starts as a preview: what it would answer is shown on each message, nothing is sent.
    feedbackMode: ['SIMULATE' as FeedbackRoutingMode],
    feedbackInstructions: [''],
    feedbackAgent: [''],
    feedbackJiraProjectKey: [''],
    feedbackSlackIntegration: [''],
    feedbackBugWorkflowType: [''],
    feedbackMaxPerDay: [20],
    feedbackTriagers: [''],
    feedbackHoldMinutes: [30],
    feedbackAskAuthor: [true],
    feedbackInfoWaitHours: [48],
    feedbackAckReaction: ['eyes'],
    feedbackMemoryIntegration: [''],
  })

  /** The form values as a signal, for what the template derives from them (the OnPush view does not follow the form by itself). */
  private readonly formValues = signal(this.form.getRawValue())
  /** The AgentOS namespaces the user can read; empty (not loaded, or AgentOS unreachable) = the fields stay text inputs. */
  protected readonly namespaces = signal<NamespaceOption[]>([])
  /** The agents of the namespace of the form; empty = the field stays a text input. */
  protected readonly agents = signal<AgentOption[]>([])
  /** The workflow definitions registered in Factory; empty (not loaded, or Factory unreachable) = the field stays a text input. */
  protected readonly workflowTypes = signal<WorkflowTypeOption[]>([])
  protected readonly workflowOptions = computed(() => workflowChoices(this.workflowTypes()))
  /** The Factory workstreams the user may read; empty (not loaded, or unreadable) = the filter stays a text input. */
  protected readonly workstreams = signal<FactoryWorkstreamOption[]>([])
  protected readonly workstreamChoices = computed(() =>
    this.workstreams().map((w) => ({ id: w.workstreamId, label: w.name || w.workstreamId }))
  )
  protected readonly unlistedWorkstream = computed(() =>
    unlisted(this.formValues().factoryWorkstream, this.workstreamChoices())
  )
  /** A Factory executions watch stored before scopes existed: it reads its ONE namespace and an edit never widens it. */
  protected readonly legacyFactory = signal(false)
  /** The namespace being asked its agents (typed or picked), debounced. */
  private readonly agentsOf = new Subject<string>()

  /** The value of a field that the list does not offer (a watch stored with another namespace...), kept as an option so it is never lost. */
  protected readonly unlistedNamespace = computed(() => unlisted(this.formValues().namespaceId, this.namespaces()))
  protected readonly unlistedFactoryNamespace = computed(() =>
    unlisted(this.formValues().factoryNamespaceId, this.namespaces())
  )
  protected readonly unlistedAgent = computed(() => unlisted(this.formValues().agentConfigId, this.agents()))
  /** The architect of a stored watch that the namespace list does not offer (renamed, or listed later): kept so it is never lost. */
  protected readonly unlistedArchitect = computed(() => {
    const name = this.formValues().architectAgent.trim()
    return name && !this.agents().some((a) => a.name === name) ? name : null
  })
  /** Why the failure analysis cannot be saved (same rules as the service), null when it can or when the kind has none. */
  protected readonly failureProblem = computed(() => {
    if (this.kind() !== KIND_FACTORY_RUNS) return null
    const v = this.formValues()
    return failureAnalysisProblem({
      response: v.failureResponse,
      architectAgent: v.architectAgent,
      jiraProjectKey: v.failureJiraProjectKey,
    })
  })
  protected readonly unlistedWorkflowType = computed(() =>
    unlisted(this.formValues().workflowType, this.workflowOptions())
  )

  /** The type the form currently works with: chosen, detected, inspected, or the one of the watch being edited. Jira by default. */
  protected readonly kind = signal<SourceKind>(KIND_JIRA)
  /** Whether `kind` is really known (chosen, detected, forced, inspected or edited) or just the default. */
  protected readonly kindKnown = signal(false)
  /** Name of the detected type as the service says it; the kinds list names it otherwise. */
  private readonly detectedLabel = signal<string | null>(null)
  /** The type the user clicked in the selector; empty = follow the detection of the pasted address. */
  protected readonly forcedKind = signal('')
  /** Readiness settings of the watch as stored (criteria the form has no field for are kept as they are). */
  private storedReadiness: ReadinessRules | undefined
  /** The criteria JEV checks: the ones of the watch, else the defaults of the service. */
  protected readonly readinessCriteria = signal(DEFAULT_READINESS_CRITERIA)

  /** An existing watch is edited: its type is fixed. */
  protected readonly editing = signal(false)

  protected readonly kinds = signal<SourceKindInfo[]>(FALLBACK_SOURCE_KINDS)
  protected readonly sources = signal<WatchSource[]>([])
  protected readonly selected = signal<Set<string>>(new Set())
  protected readonly ignored = signal<string[]>([])
  protected readonly origin = signal<WatchOrigin | null>(null)
  protected readonly selectedDays = signal<Set<DayOfWeek>>(new Set())
  protected readonly inspecting = signal(false)
  protected readonly saving = signal(false)
  protected readonly error = signal<string | null>(null)
  private readonly formValid = signal(false)
  /** True while an existing watch is loaded into the form (its fields are not defaults to re-apply). */
  private filling = false
  /** What was typed in the field, to be sent to the detection once typing stops. */
  private readonly typed = new Subject<string>()

  protected readonly isJira = computed(() => this.kind() === KIND_JIRA)
  protected readonly isLog = computed(() => this.kind() === KIND_DATADOG)
  protected readonly isGithub = computed(() => isGithubKind(this.kind()))
  protected readonly isGithubIssues = computed(() => this.kind() === KIND_GITHUB_ISSUES)
  protected readonly isRuns = computed(() => this.kind() === KIND_GITHUB_ACTIONS)
  protected readonly isFactory = computed(() => this.kind() === KIND_FACTORY_RUNS)
  protected readonly isSlack = computed(() => this.kind() === KIND_SLACK_CHANNEL)
  protected readonly feedbackModes: FeedbackRoutingMode[] = ['OFF', 'SIMULATE', 'ON']
  protected readonly feedbackModeLabels: Record<FeedbackRoutingMode, string> = {
    OFF: 'Sorting only',
    SIMULATE: 'Preview',
    ON: 'Live',
  }
  protected readonly waitDelays = [5, 10, 15]
  /** A Datadog widget query is read from the dashboard as it is, and so is a runs source (built from its filters); the others are queries you may refine. */
  protected readonly queryEditable = computed(
    () => this.kind() !== KIND_DATADOG && this.kind() !== KIND_GITHUB_ACTIONS && this.kind() !== KIND_FACTORY_RUNS
  )
  protected readonly originTitle = computed(() => this.origin()?.title ?? null)
  protected readonly originUrl = computed(() => this.origin()?.url ?? null)

  protected readonly kindInfo = computed(() => this.kinds().find((k) => k.kind === this.kind()))
  /** The modes the type supports, as the service says (GitHub Actions: ALERT only, GitHub issues: ALERT or FIX); every mode when it says nothing. */
  protected readonly availableModes = computed(
    () =>
      this.kindInfo()?.modes ??
      (this.isRuns() || this.isFactory()
        ? (['ALERT'] as WatchMode[])
        : this.isGithubIssues()
          ? (['ALERT', 'FIX'] as WatchMode[])
          : this.modes)
  )
  /** The settings that apply to this kind and mode: the form shows these and nothing else (hidden ones keep their value). */
  protected readonly fields = computed(() => watchFields(this.kind(), this.formValues().mode, this.availableModes()))
  protected readonly alertNote = computed(() => alertOnlyNote(this.kind()))
  /** A warning when the Supervisor would never read the instructions (they come with a wake-up). */
  protected readonly wakeupHint = computed(() => {
    const v = this.formValues()
    return supervisorHint(this.kind(), v.mode, v.supervisorWakeup, v.supervisorInstructions)
  })
  /** What the collapsed Advanced block holds, in one line. */
  protected readonly advanced = computed(() => {
    const v = this.formValues()
    const slack = this.isSlack()
      ? `${this.feedbackModeLabels[v.feedbackMode]} · architect ${v.feedbackAgent.trim() || 'by default'} · `
      : ''
    return (
      slack +
      advancedSummary(
        this.fields(),
        {
          agentConfigId: v.agentConfigId,
          maxWorkflowsPerSweep: Number(v.maxWorkflowsPerSweep),
          maxWorkflowsPerDay: Number(v.maxWorkflowsPerDay),
          stormThreshold: Number(v.stormThreshold),
          ignorePatterns: v.ignorePatterns,
          baseline: v.baseline,
        },
        this.isSlack()
      )
    )
  })
  protected readonly feedbackInstructionsMax = FEEDBACK_INSTRUCTIONS_MAX
  /** Under the Slack instructions: where the watch stands (a new one starts as a preview). */
  protected readonly routingNote = computed(() => feedbackRoutingNote(this.formValues().feedbackMode, !!this.id()))
  protected readonly itemWord = computed(() => (this.isGithubIssues() ? 'issue' : 'ticket'))
  protected readonly instructionsPlaceholder = computed(() =>
    this.isSlack()
      ? 'e.g. Group the feedback about the same screen. Ask me before handing over anything about billing.'
      : this.isFactory() || this.isRuns()
        ? 'e.g. A failure on main at night: check it first thing and tell me only if it is not a flaky test.'
        : 'e.g. Group the tickets of the same component in one order. Never relaunch a run on Friday afternoon: ask me.'
  )
  private readonly runOptionsState = signal<GithubRunOptions>(EMPTY_RUN_OPTIONS)
  /** Why the run filters cannot be saved (same rules as the service), null when they can. */
  protected readonly runOptionsProblem = computed(() =>
    this.isRuns() ? runOptionsError(this.runOptionsState()) : null
  )
  protected readonly kindText = computed(
    () => this.detectedLabel() ?? kindName(this.kindInfo() ?? { kind: this.kind() })
  )
  protected readonly placeholder = computed(() => inspectPlaceholder(this.kinds()))
  /** Once the kind is known the field asks for what that kind watches (a channel, a filter…), not for "a URL or a query". */
  private readonly sourceKindField = computed(() => (this.kindKnown() ? sourceField(this.kind()) : null))
  protected readonly sourceLabel = computed(() => this.sourceKindField()?.label ?? 'What to watch (address or query)')
  protected readonly sourcePlaceholder = computed(() => this.sourceKindField()?.placeholder ?? this.placeholder())
  protected readonly help = computed(() => pasteHelp(this.kinds()))
  protected readonly hint = computed(() => kindHint(this.kindInfo()))

  /**
   * A Datadog dashboard must be inspected to pick its widgets. Any other source is built by the service from the pasted
   * address (nothing to inspect first), unless several sources are shown, of which at least one must stay selected.
   */
  protected readonly canSave = computed(() => {
    const named = this.isSlack() || this.formValues().name.trim().length > 0
    const ready =
      named && this.formValid() && !this.saving() && this.runOptionsProblem() === null && this.failureProblem() === null
    if (this.isLog()) return ready && this.sources().length > 0 && this.selected().size > 0
    return ready && (this.sources().length <= 1 || this.selected().size > 0)
  })

  constructor() {
    this.form.statusChanges.subscribe(() => this.formValid.set(this.form.valid))
    this.form.valueChanges.subscribe(() => {
      this.runOptionsState.set(this.currentRunOptions())
      this.formValues.set(this.form.getRawValue())
    })
    // Another namespace means other agents to pick from.
    this.form.controls.namespaceId.valueChanges.subscribe((value) => this.agentsOf.next(value))
    this.agentsOf
      .pipe(
        debounceTime(AGENTS_DEBOUNCE_MS),
        map((value) => value.trim()),
        distinctUntilChanged(),
        switchMap((namespaceId) => (namespaceId ? this.api.agents(namespaceId) : of<AgentOption[]>([]))),
        takeUntilDestroyed()
      )
      .subscribe((list) => this.agents.set(list))
    // Another address means other sources to read: they must be read again with "Inspect", and its type detected again.
    this.form.controls.dashboard.valueChanges.subscribe((value) => {
      this.resetInspection()
      // Editing: the stored filters belong to the previous address and must not override the ones the new address carries.
      if (!this.filling && this.editing() && this.isRuns()) this.applyRunOptions(EMPTY_RUN_OPTIONS)
      if (!this.filling && !this.editing()) this.typed.next(value)
    })
    this.typed
      .pipe(
        debounceTime(DETECT_DEBOUNCE_MS),
        switchMap((value) => (value.trim() ? this.api.detect(value.trim()) : of(null))),
        takeUntilDestroyed()
      )
      .subscribe((result) => this.onDetected(result))
  }

  ngOnInit(): void {
    this.api.sourceKinds().subscribe({
      next: (list) => this.kinds.set(list),
      // Not fatal: the form keeps offering the built-in kinds.
      error: () => this.kinds.set(FALLBACK_SOURCE_KINDS),
    })
    this.api.namespaces().subscribe((list) => {
      this.namespaces.set(list)
      if (!this.editing()) this.selectDefaultNamespace(list)
    })
    this.api.workflowTypes().subscribe((list) => this.workflowTypes.set(list))
    this.api.factoryWorkstreams().subscribe((list) => this.workstreams.set(list))
    const id = this.id()
    if (!id) {
      // A new watch starts on Jira, with the defaults of a ticket source (the form fields start with the log ones).
      this.kindKnown.set(true)
      this.applyKindDefaults(KIND_JIRA)
      this.agentsOf.next(this.form.getRawValue().namespaceId)
      return
    }
    this.editing.set(true)
    this.api.watch(id).subscribe({
      next: (summary) => this.fill(summary.watch),
      error: (e) => this.error.set(errorMessage(e)),
    })
  }

  protected readonly baselineLabelOf = (scope: BaselineScope): string => baselineLabel(scope, this.itemWord())
  protected readonly baselineHintOf = baselineHint

  protected modeText(mode: WatchMode): string {
    return modeLabel(this.kind(), mode)
  }

  protected nameOf(info: SourceKindInfo): string {
    return kindName(info)
  }

  /**
   * A new watch whose namespace is still the placeholder (or one the user cannot read) starts on the default namespace
   * of AgentOS, else the first one; the choice is remembered like a namespace typed on the Connections page.
   */
  private selectDefaultNamespace(list: NamespaceOption[]): void {
    const current = this.form.getRawValue().namespaceId.trim()
    if (list.length === 0 || (current && current !== 'default' && list.some((ns) => ns.id === current))) return
    const id = list.find((ns) => ns.default)?.id ?? list[0]?.id
    if (!id) return
    this.form.controls.namespaceId.setValue(id)
    this.namespaceStore.set(id)
  }

  protected queryLabel(): string {
    if (this.isJira()) return 'JQL'
    return this.kind() === KIND_GITHUB_ISSUES ? 'GitHub search (scoped: repo:, org: or user:)' : 'Query'
  }

  protected ignoredReason(): string {
    if (this.isRuns() || this.isFactory())
      return 'filters that are not used: every status is read to follow transitions'
    return this.isLog() ? 'widgets without a log query' : 'not usable as a source'
  }

  protected iconOf(kind: SourceKind): string {
    return sourceKindIcon(kind)
  }

  /** The user clicks a source type: it wins over the detection of the pasted address, and what was inspected for the other type is dropped. */
  protected selectKind(kind: SourceKind): void {
    this.forcedKind.set(kind)
    this.resetInspection()
    this.setKind(kind, null)
  }

  /** Back to the detection of the pasted address. */
  protected autoDetect(): void {
    this.forcedKind.set('')
    this.resetInspection()
    this.typed.next(this.form.getRawValue().dashboard)
  }

  /** Datadog only: reads the dashboard so its log widgets can be picked. The other types are built from the pasted address at save. */
  protected inspect(): void {
    if (!this.isLog() || this.inspecting() || !this.form.value.dashboard) return
    const v = this.form.getRawValue()
    this.inspecting.set(true)
    this.error.set(null)
    // The type is only sent when it is not up to the service: forced by the user, or fixed by the watch edited.
    const asked = this.editing() ? this.kind() : this.forcedKind() || undefined
    this.api.inspect(asked, v.dashboard.trim(), v.namespaceId.trim()).subscribe({
      next: (result) => {
        this.inspecting.set(false)
        // The service tells the type it read; the form (rules defaults...) follows it.
        if (result.origin.kind && !this.editing()) this.setKind(result.origin.kind, null)
        this.sources.set(result.sources)
        this.selected.set(new Set(result.sources.map((s) => s.id)))
        this.ignored.set(result.ignored)
        this.origin.set(result.origin)
        if (!this.form.getRawValue().name) {
          const title = result.origin.title ?? result.sources[0]?.title
          if (title) this.form.patchValue({ name: title })
        }
        if (result.sources.length === 0) this.error.set('This dashboard has no log widget.')
      },
      error: (e) => {
        this.inspecting.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  protected toggleSource(id: string): void {
    this.selected.update((set) => toggled(set, id))
  }

  protected setQuery(id: string, query: string): void {
    this.sources.update((list) => list.map((s) => (s.id === id ? { ...s, query } : s)))
  }

  protected dayOn(day: DayOfWeek): boolean {
    return this.selectedDays().has(day)
  }

  protected toggleDay(day: DayOfWeek): void {
    this.selectedDays.update((set) => toggled(set, day))
  }

  protected intervalLabel(minutes: number): string {
    if (minutes < 60) return `${minutes} minutes`
    if (minutes === 60) return '1 hour'
    if (minutes < 1440) return `${minutes / 60} hours`
    return '24 hours'
  }

  protected save(): void {
    if (!this.canSave()) return
    this.saving.set(true)
    this.error.set(null)
    const id = this.id()
    const v = this.form.getRawValue()
    // The filters of a runs watch, and the delay of a Factory executions watch, live in its source: a new address (nothing inspected) is
    // read once here to get it.
    const read$ =
      (this.isRuns() || this.isFactory()) && this.sources().length === 0
        ? this.api
            .inspect(this.kind(), this.isFactory() ? '' : v.dashboard.trim(), this.readNamespace(v))
            .pipe(map((result) => result.sources))
        : of<WatchSource[]>([])
    read$
      .pipe(
        switchMap((read) => {
          const input = this.toInput(read)
          return id ? this.api.update(id, input) : this.api.create(input)
        })
      )
      .subscribe({
        next: (watch) => this.router.navigate(['/watches', watch.id]),
        error: (e) => {
          this.saving.set(false)
          this.error.set(errorMessage(e))
        },
      })
  }

  /**
   * The sources to send. A Datadog dashboard, or several sources shown to pick from: the chosen ones. Otherwise nothing: the
   * service builds the source from the pasted address (create, or the address edited) or keeps the stored one. Only the run
   * filters of a GitHub Actions source are laid over the source (the stored one, else the one just read) since they have no
   * other way to reach the service.
   */
  private sourcesInput(read: WatchSource[]): { sources: WatchSource[]; sourceIds: string[] } {
    const shown = this.sources()
    if (this.isLog() || shown.length > 1) {
      return {
        sources: shown.map((s): WatchSource => ({ ...s, enabled: this.selected().has(s.id) })),
        sourceIds: [...this.selected()],
      }
    }
    if (this.isFactory()) {
      const delay = Number(this.form.getRawValue().waitDelay)
      const source = shown[0] ?? read[0]
      if (source) {
        const laid: WatchSource = { ...source, config: { ...(source.config ?? {}), waitDelayMinutes: delay } }
        return {
          sources: [{ ...laid, enabled: shown[0] ? this.selected().has(laid.id) : true }],
          sourceIds: shown[0] ? [...this.selected()] : [laid.id],
        }
      }
    }
    if (this.isRuns()) {
      const typed = this.currentRunOptions()
      const stored = shown[0]
      if (stored) {
        return {
          sources: [{ ...withRunOptions(stored, typed), enabled: this.selected().has(stored.id) }],
          sourceIds: [...this.selected()],
        }
      }
      const found = read[0]
      if (found) {
        const merged = withRunOptions(found, mergeRunOptions(runOptionsOf(found), typed))
        return { sources: [{ ...merged, enabled: true }], sourceIds: [merged.id] }
      }
    }
    return { sources: [], sourceIds: [] }
  }

  /** What the service (or the local guess) says of the address being typed. The user's choice wins over it; no answer keeps the current type. */
  private onDetected(result: DetectResult | null): void {
    if (this.editing() || this.forcedKind()) return
    if (result?.kind) this.setKind(result.kind, result.label)
  }

  /**
   * Another type to work with. The defaults of the rules depend on what is watched (log thresholds mean nothing for a
   * ticket), so they switch with it, except while a watch is loaded into the form.
   */
  private setKind(kind: SourceKind, label: string | null): void {
    this.kindKnown.set(true)
    this.detectedLabel.set(label)
    if (kind === this.kind()) return
    if (!this.filling) this.applyKindDefaults(kind)
    else this.kind.set(kind)
    this.syncDashboardRequired()
  }

  /** A Factory executions watch needs nothing pasted: the address field is hidden and not required. Every other kind needs it. */
  private syncDashboardRequired(): void {
    const control = this.form.controls.dashboard
    if (this.kind() === KIND_FACTORY_RUNS) control.clearValidators()
    else control.setValidators(Validators.required)
    control.updateValueAndValidity({ emitEvent: false })
    this.formValid.set(this.form.valid)
  }

  /** Switch to a type and set the form fields whose default depends on it. */
  private applyKindDefaults(kind: SourceKind): void {
    this.kind.set(kind)
    // GitHub Actions only supports ALERT: the form never offers, nor keeps, another mode. A new Jira or GitHub issues watch starts in
    // FIX, so that a ticket put in the filter (or an unassigned issue) really launches a Factory workflow; the other kinds start in ALERT.
    // A Jira or GitHub issues watch treats the items already in its source (a human puts a ticket in Ready, the issues are the
    // unassigned ones); the other kinds hide what was there. A Factory executions watch is explicit opt-in: unchecked until the user ticks it.
    // (Datadog, GitHub Actions and Slack keep their hidden default.)
    const treatsExisting = kind === KIND_JIRA || kind === KIND_GITHUB_ISSUES
    this.form.patchValue({
      mode: treatsExisting ? 'FIX' : 'ALERT',
      baseline: !treatsExisting && kind !== KIND_FACTORY_RUNS,
      ...(kind === KIND_DATADOG
        ? { statuses: LOG_STATUSES, minOccurrences: LOG_MIN_OCCURRENCES }
        : { statuses: '', minOccurrences: 1 }),
    })
  }

  private resetInspection(): void {
    this.sources.set([])
    this.selected.set(new Set())
    this.ignored.set([])
    this.origin.set(null)
  }

  /**
   * The namespace a source is READ in: the connections of the watch's namespace. (A Factory executions watch reads no namespace of its own here:
   * which Factory namespaces it reads is decided by the server from its scope and its owner.)
   */
  private readNamespace(v: { namespaceId: string }): string {
    return v.namespaceId.trim()
  }

  private currentRunOptions(): GithubRunOptions {
    const v = this.form.getRawValue()
    return {
      workflow: v.runWorkflow.trim(),
      branch: v.runBranch.trim(),
      event: v.runEvent.trim(),
      actor: v.runActor.trim(),
      notifySuccess: v.runNotifySuccess,
    }
  }

  private applyRunOptions(options: GithubRunOptions): void {
    this.form.patchValue({
      runWorkflow: options.workflow,
      runBranch: options.branch,
      runEvent: options.event,
      runActor: options.actor,
      runNotifySuccess: options.notifySuccess,
    })
  }

  private fill(watch: Watch): void {
    const origin = watchOrigin(watch)
    const kind = origin.kind ?? KIND_DATADOG
    this.filling = true
    this.form.patchValue({
      // A JQL pasted as is has no URL: the query of the source stands for it.
      dashboard: origin.url ?? origin.ref ?? watch.sources[0]?.query ?? '',
      name: watch.name,
      namespaceId: watch.namespaceId,
      agentConfigId: watch.agentConfigId ?? '',
      everyMinutes: watch.schedule.everyMinutes,
      minOccurrences: watch.rules.minOccurrences,
      criticalScore: watch.rules.criticalScore,
      statuses: watch.rules.statuses.join(', '),
      criticalServices: watch.rules.criticalServices.join(', '),
      ignorePatterns: watch.rules.ignorePatterns.join('\n'),
      mode: watch.actions.mode,
      slackChannel: watch.actions.slackChannel ?? '',
      notifyUser: watch.actions.notifyUser ?? '',
      jiraProjectKey: watch.actions.jiraProjectKey ?? '',
      workflowType: watch.actions.workflowType,
      factoryNamespaceId: watch.actions.factoryNamespaceId ?? '',
      maxWorkflowsPerSweep: watch.actions.maxWorkflowsPerSweep,
      maxWorkflowsPerDay: watch.actions.maxWorkflowsPerDay,
      stormThreshold: watch.actions.stormThreshold,
      supervisorWakeup: watch.actions.supervisorWakeup ?? 'ON_FAILURE',
      holdMultiReadyForSupervisor: watch.actions.holdMultiReadyForSupervisor ?? false,
      supervisorInstructions: watch.actions.supervisorInstructions ?? '',
      onStart: watch.actions.ticketTransitions?.onStart ?? '',
      onPullRequest: watch.actions.ticketTransitions?.onPullRequest ?? '',
      readinessEnabled: watch.rules.readiness?.enabled ?? true,
      baseline: watch.rules.baseline ?? false,
    })
    this.filling = false
    this.storedReadiness = watch.rules.readiness
    this.readinessCriteria.set(
      watch.rules.readiness?.criteria?.length ? watch.rules.readiness.criteria : DEFAULT_READINESS_CRITERIA
    )
    if (!INTERVALS.includes(watch.schedule.everyMinutes)) {
      this.intervals = [...INTERVALS, watch.schedule.everyMinutes].sort((a, b) => a - b)
    }
    // Set after the patch above: changing the pasted address would have emptied them.
    this.kind.set(kind)
    this.kindKnown.set(true)
    this.sources.set(watch.sources)
    this.selected.set(new Set(watch.sources.filter((s) => s.enabled).map((s) => s.id)))
    this.origin.set(origin)
    if (kind === KIND_GITHUB_ACTIONS) this.applyRunOptions(runOptionsOf(watch.sources[0]))
    if (kind === KIND_SLACK_CHANNEL) {
      const routing = watch.actions.feedbackRouting
      this.form.patchValue({
        feedbackMode: routing?.mode ?? 'OFF',
        feedbackInstructions: routing?.instructions ?? '',
        feedbackAgent: routing?.architectAgent ?? '',
        feedbackJiraProjectKey: routing?.jiraProjectKey ?? '',
        feedbackSlackIntegration: routing?.slackIntegration ?? '',
        feedbackBugWorkflowType: routing?.bugWorkflowType ?? '',
        feedbackMaxPerDay: routing?.maxPerDay ?? 20,
        feedbackTriagers: (routing?.triagers ?? []).join(', '),
        feedbackHoldMinutes: routing?.holdMinutes ?? 30,
        feedbackAskAuthor: routing?.askAuthor ?? true,
        feedbackInfoWaitHours: routing?.infoWaitHours ?? 48,
        feedbackAckReaction: routing?.ackReaction ?? 'eyes',
        feedbackMemoryIntegration: routing?.memoryIntegration ?? '',
      })
    }
    if (kind === KIND_FACTORY_RUNS) {
      // A watch stored before scopes existed reads ONE namespace: it is shown as such and never widened by an edit.
      this.legacyFactory.set(isLegacyFactoryActions(watch.actions))
      this.form.patchValue({ factoryWorkstream: watch.actions.factoryWorkstream ?? '' })
      const stored = Number(watch.sources[0]?.config?.['waitDelayMinutes'])
      this.form.patchValue({ waitDelay: this.waitDelays.includes(stored) ? stored : 10 })
      // A watch stored before the analysis existed has none: it reads ALERT_ONLY, nothing is activated by opening and saving it.
      const analysis = watch.actions.failureAnalysis
      this.form.patchValue({
        failureResponse: analysis?.response ?? 'ALERT_ONLY',
        architectAgent: analysis?.architectAgent ?? '',
        failureJiraProjectKey: analysis?.jiraProjectKey ?? '',
      })
    }
    this.selectedDays.set(new Set(watch.schedule.days))
    this.syncDashboardRequired()
    this.formValid.set(this.form.valid)
  }

  private toInput(read: WatchSource[] = []): WatchInput {
    const v = this.form.getRawValue()
    const kind = this.kind()
    const jira = kind === KIND_JIRA
    const issues = kind === KIND_GITHUB_ISSUES
    const runs = kind === KIND_GITHUB_ACTIONS
    const factory = kind === KIND_FACTORY_RUNS
    const alertOnly = isAlertOnlyKind(kind)
    const ticketLike = jira || issues
    const blankToUndefined = (s: string): string | undefined => (s.trim() ? s.trim() : undefined)
    const onStart = blankToUndefined(v.onStart)
    const onPullRequest = blankToUndefined(v.onPullRequest)
    const { sources, sourceIds } = this.sourcesInput(read)
    return {
      // A Slack watch needs no name to be created: it is named after its channel.
      name:
        v.name.trim() ||
        (kind === KIND_SLACK_CHANNEL ? `Feedback ${v.dashboard.trim().split('/').pop() ?? ''}`.trim() : ''),
      namespaceId: v.namespaceId.trim(),
      kind,
      dashboard: factory ? '' : v.dashboard.trim(),
      sources,
      sourceIds,
      agentConfigId: blankToUndefined(v.agentConfigId),
      schedule: { everyMinutes: Number(v.everyMinutes), days: DAYS.map((d) => d.value).filter((d) => this.dayOn(d)) },
      rules: {
        minOccurrences: Number(v.minOccurrences),
        criticalScore: Number(v.criticalScore),
        statuses: splitList(v.statuses).map((s) => (ticketLike ? s : s.toLowerCase())),
        criticalServices: splitList(v.criticalServices),
        ignorePatterns: splitList(v.ignorePatterns, /\n/),
        // Sent as the form holds it, for every kind (a Factory executions watch included: the explicit choice of the user, false unless ticked).
        baseline: v.baseline,
        // The criteria stay as stored (the form only switches the analysis on or off); a Jira or GitHub issues watch has the switch.
        readiness: ticketLike ? { ...this.storedReadiness, enabled: v.readinessEnabled } : this.storedReadiness,
      },
      actions: {
        // GitHub Actions and Factory executions are ALERT only (the service refuses anything else, with the reason); GitHub issues: ALERT or FIX.
        mode: alertOnly ? 'ALERT' : v.mode,
        slackChannel: blankToUndefined(v.slackChannel),
        notifyUser: blankToUndefined(v.notifyUser),
        // No Jira ticket is ever created for a GitHub item: nothing Jira-specific is sent for it.
        jiraProjectKey: jira || isGithubKind(kind) || factory ? undefined : blankToUndefined(v.jiraProjectKey),
        workflowType: v.workflowType.trim() || 'bug-fix',
        // Factory executions: a legacy watch keeps its namespace and no scope; a new one is ALL, or WORKSTREAM when the optional filter is set.
        // Never a URL, never a namespace typed by the user: the server decides which namespaces the owner may read.
        ...(factory
          ? factoryScopeInput({
              legacy: this.legacyFactory(),
              workstream: v.factoryWorkstream,
              legacyNamespaceId: v.factoryNamespaceId,
            })
          : { factoryNamespaceId: runs ? undefined : blankToUndefined(v.factoryNamespaceId) }),
        maxWorkflowsPerSweep: Number(v.maxWorkflowsPerSweep),
        maxWorkflowsPerDay: Number(v.maxWorkflowsPerDay),
        stormThreshold: Number(v.stormThreshold),
        // The Supervisor follows every kind of watch: its wake-up and instructions are sent whatever the mode.
        supervisorWakeup: v.supervisorWakeup,
        holdMultiReadyForSupervisor: watchFields(kind, v.mode, this.availableModes()).holdMultiReady
          ? Boolean(v.holdMultiReadyForSupervisor)
          : false,
        supervisorInstructions: blankToUndefined(v.supervisorInstructions),
        ticketTransitions: jira && (onStart || onPullRequest) ? { onStart, onPullRequest } : undefined,
        failureAnalysis: factory ? this.failureAnalysisInput(v) : undefined,
        feedbackRouting:
          kind === KIND_SLACK_CHANNEL
            ? {
                mode: v.feedbackMode,
                architectAgent: blankToUndefined(v.feedbackAgent),
                jiraProjectKey: blankToUndefined(v.feedbackJiraProjectKey)?.toUpperCase(),
                slackIntegration: blankToUndefined(v.feedbackSlackIntegration),
                bugWorkflowType: blankToUndefined(v.feedbackBugWorkflowType),
                maxPerDay: Number(v.feedbackMaxPerDay),
                triagers: (v.feedbackTriagers ?? '')
                  .split(/[\s,;]+/)
                  .map((t) => t.trim())
                  .filter((t) => t.length > 0),
                holdMinutes: Number(v.feedbackHoldMinutes),
                askAuthor: Boolean(v.feedbackAskAuthor),
                infoWaitHours: Number(v.feedbackInfoWaitHours),
                ackReaction: (v.feedbackAckReaction ?? '').trim().replace(/^:+|:+$/g, ''),
                memoryIntegration: blankToUndefined(v.feedbackMemoryIntegration),
                instructions: blankToUndefined(v.feedbackInstructions),
              }
            : undefined,
      },
    }
  }

  /** Only what the chosen response uses is sent: ALERT_ONLY carries no agent and no project, DIAGNOSE no project. */
  private failureAnalysisInput(v: {
    failureResponse: FailureResponse
    architectAgent: string
    failureJiraProjectKey: string
  }): FailureAnalysis {
    const trimmed = (s: string): string | undefined => (s.trim() ? s.trim() : undefined)
    if (v.failureResponse === 'ALERT_ONLY') return { response: 'ALERT_ONLY' }
    return {
      response: v.failureResponse,
      architectAgent: trimmed(v.architectAgent),
      jiraProjectKey: v.failureResponse === 'DIAGNOSE_AND_TICKET' ? trimmed(v.failureJiraProjectKey) : undefined,
    }
  }
}

function toggled<T>(set: Set<T>, value: T): Set<T> {
  const next = new Set(set)
  if (next.has(value)) next.delete(value)
  else next.add(value)
  return next
}
