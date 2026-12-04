import {
  ChangeDetectionStrategy,
  Component,
  ElementRef,
  OnDestroy,
  ViewChild,
  computed,
  effect,
  inject,
  signal,
} from '@angular/core'
import { DatePipe, NgTemplateOutlet } from '@angular/common'
import {
  DEFAULT_DRAWER_WIDTH,
  DEFAULT_PROMPT_HEIGHT,
  MAX_DRAWER_WIDTH,
  MAX_PROMPT_HEIGHT,
  MIN_DRAWER_WIDTH,
  MIN_PROMPT_HEIGHT,
  SupervisorDrawerService,
} from './supervisor-drawer.service'
import { NarrativeBlock, NarrativeRun, formatDuration, formatTokens, narrativeBlocks, toolCallIcon } from './narrative'
import {
  SupervisorChatItem,
  SupervisorToolGroupSummary,
  groupSupervisorMessages,
  summarizeSupervisorToolGroup,
  supervisorToolRunKey,
} from './supervisor-tool-groups'
import {
  ConfigChangeView,
  ConfigFieldChange,
  ConfigOperationView,
  ConfigSecretInput,
  SupervisorCasePrompt,
  SupervisorEntry,
  SupervisorToolCall,
} from '../../core/models'
import { DiffRow, diffLines } from './field-diff'

/**
 * The right-hand Agent drawer: what the supervisor did (compact tool call pills, then the narrative of the latest sweep), the `THE AGENT ASKS`
 * cards waiting for an answer, the conversation, and the prompt bar. It sits beside the page (split view), not over it.
 */
@Component({
  selector: 'dc-supervisor-drawer',
  imports: [DatePipe, NgTemplateOutlet],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <aside class="drawer" [class.resizing]="resizing()" aria-label="Supervisor agent">
      <div
        class="resize-handle"
        role="separator"
        aria-orientation="vertical"
        aria-label="Resize supervisor drawer"
        tabindex="0"
        [attr.aria-valuemin]="minWidth"
        [attr.aria-valuemax]="maxWidth"
        [attr.aria-valuenow]="drawer.width()"
        title="Drag to resize (double-click to reset)"
        (pointerdown)="startResize($event)"
        (dblclick)="resetWidth()"
        (keydown.arrowLeft)="nudgeWidth(24, $event)"
        (keydown.arrowRight)="nudgeWidth(-24, $event)"
      ></div>
      <header class="drawer-head">
        <b>Supervisor agent</b>
        @if (drawer.feed()?.agentName; as agent) {
          <span class="muted mono">{{ agent }}</span>
        }
        @if (drawer.busy()) {
          <span class="thinking-badge" role="status" aria-live="polite">
            <span class="dot"></span>
            Thinking…
          </span>
        }
        <button
          type="button"
          class="btn btn-secondary btn-icon btn-sm close"
          (click)="drawer.toggle()"
          title="Close"
          aria-label="Close the agent drawer"
        >
          <span class="material-icons ico lg" aria-hidden="true">close</span>
        </button>
      </header>

      <div class="feed" #feedContainer (scroll)="onFeedScroll()">
        @if (drawer.error(); as error) {
          <div class="alert" role="alert">{{ error }}</div>
        }

        @for (q of drawer.questions(); track q.incidentId) {
          <section class="asks" aria-label="The agent asks">
            <div class="asks-head">THE AGENT ASKS</div>
            <div class="asks-ticket">
              <b>{{ q.ticketKey }}</b>
              @if (q.title !== q.ticketKey) {
                <span class="muted"> · {{ q.title }}</span>
              }
            </div>
            <p class="asks-prompt">{{ q.prompt }}</p>
            <div class="row">
              @for (o of q.options; track o.id) {
                <button
                  class="btn btn-sm"
                  [class.btn-primary]="o.id === 'SEQUENCE'"
                  [class.btn-secondary]="o.id !== 'SEQUENCE'"
                  [disabled]="drawer.answering() === q.incidentId"
                  (click)="drawer.answer(q.incidentId, o.id)"
                >
                  {{ o.label }}
                </button>
              }
            </div>
          </section>
        }

        @for (e of entries(); track e.id) {
          <section class="entry">
            <div class="entry-head muted">{{ e.watchName }} · {{ e.at | date: 'dd/MM HH:mm' }}</div>
            @if (e.toolCalls.length > 1) {
              <ng-container *ngTemplateOutlet="toolGroupCard; context: { groupId: 'entry-' + e.id, calls: e.toolCalls }" />
            } @else if (e.toolCalls[0]; as firstCall) {
              <div class="pills">
                <ng-container *ngTemplateOutlet="toolPill; context: { $implicit: firstCall }" />
              </div>
            }
            @if (e.narrative) {
              <div class="narrative">
                <ng-container *ngTemplateOutlet="markdownBlocks; context: { $implicit: blocks(e) }" />
              </div>
            }
          </section>
        } @empty {
          @if (drawer.questions().length === 0) {
            <p class="muted empty-feed">Nothing yet. The supervisor reports here once a watch in mode Fix has swept.</p>
          }
        }

        @if (chatItems().length > 0 || drawer.casePrompts().length > 0 || drawer.busy()) {
          <section class="chat" aria-label="Conversation">
            @for (item of chatItems(); track trackChatItem(item)) {
              @if (item.kind === 'toolGroup') {
                <ng-container *ngTemplateOutlet="toolGroupCard; context: { groupId: item.groupId, calls: item.calls }" />
              } @else if (item.kind === 'tool') {
                <ng-container *ngTemplateOutlet="toolPill; context: { $implicit: item.toolCall }" />
              } @else {
                <div class="msg" [class]="'msg ' + item.message.role">
                  <span class="msg-role muted">{{
                    item.message.role === 'user'
                      ? 'You'
                      : item.message.role === 'question'
                        ? 'Agent asks'
                        : item.message.role === 'agent'
                          ? 'Agent'
                          : 'Supervisor'
                  }}</span>
                  @if (item.message.role === 'user') {
                    <span class="msg-text">{{ item.message.content }}</span>
                  } @else {
                    <div class="msg-md">
                      <ng-container *ngTemplateOutlet="markdownBlocks; context: { $implicit: textBlocks(item.message.content) }" />
                    </div>
                  }
                </div>
              }
            }
            @for (p of drawer.casePrompts(); track p.eventId) {
              @if (p.kind === 'CONFIG_CHANGE' && p.configChange; as plan) {
                <section class="cfg-card" aria-label="Configuration plan">
                  <header class="cfg-head">
                    <div class="cfg-heading">
                      <b>Configuration plan</b>
                      <span class="muted">proposed by {{ plan.agentName }}</span>
                    </div>
                    <p class="cfg-summary">{{ plan.summary }}</p>
                    <p class="cfg-counts muted">
                      {{ plan.operations.length }} {{ plan.operations.length === 1 ? 'step' : 'steps' }}
                      @if (configCounts(plan).pending > 0) {
                        · {{ configCounts(plan).pending }} to apply
                      }
                      @if (configCounts(plan).done > 0) {
                        · {{ configCounts(plan).done }} done
                      }
                      @if (configCounts(plan).blocked > 0) {
                        · <span class="cfg-problem">{{ configCounts(plan).blocked }} blocked</span>
                      }
                    </p>
                  </header>

                  @for (w of plan.warnings ?? []; track w) {
                    <p class="cfg-warning">{{ w }}</p>
                  }

                  <ol class="cfg-ops">
                    @for (op of plan.operations; track op.ref) {
                      <li class="cfg-op">
                        <details open>
                          <summary class="cfg-op-head">
                            <span class="cfg-op-title">
                              {{ op.order }}. {{ configActionLabel(op) }} <b>{{ op.name }}</b>
                            </span>
                            <span class="cfg-badge">{{ configScopeLabel(op) }}</span>
                            <span
                              class="cfg-status"
                              [class.done]="op.status === 'APPLIED' || op.status === 'ALREADY_APPLIED'"
                              [class.problem]="op.status === 'CONFLICT' || op.status === 'NOT_VISIBLE'"
                              >{{ configStatusLabel(op) }}</span
                            >
                          </summary>
                          <div class="cfg-op-body">
                            @if (op.action === 'CREATE' && op.value) {
                              <dl class="cfg-fields">
                                @for (f of configFields(op); track f.key) {
                                  <dt>{{ f.key }}</dt>
                                  <dd>
                                    @if (f.block) {
                                      <pre class="cfg-pre">{{ f.text }}</pre>
                                    } @else {
                                      {{ f.text }}
                                    }
                                  </dd>
                                }
                              </dl>
                            }
                            @for (ch of op.changes ?? []; track ch.path) {
                              <div class="cfg-change">
                                <code class="cfg-path">{{ ch.path }}</code>
                                @if (ch.remove) {
                                  <span class="cfg-badge">removed</span>
                                }
                                <ol class="cfg-diff" [attr.aria-label]="'Changes to ' + ch.path">
                                  @for (row of configDiffRows(ch); track $index) {
                                    @if (row.kind === 'gap') {
                                      <li class="cfg-line gap">
                                        … {{ row.count }} unchanged {{ row.count === 1 ? 'line' : 'lines' }}
                                      </li>
                                    } @else {
                                      <li class="cfg-line" [class]="row.kind">
                                        <span class="cfg-sign" aria-hidden="true">{{
                                          row.kind === 'added' ? '+' : row.kind === 'removed' ? '−' : ' '
                                        }}</span>
                                        <span class="cfg-text">{{ row.text }}</span>
                                      </li>
                                    }
                                  }
                                </ol>
                              </div>
                            }
                          </div>
                        </details>
                      </li>
                    }
                  </ol>

                  @if (plan.canApply && configPendingSecrets(plan).length > 0) {
                    <fieldset class="cfg-secrets" [disabled]="drawer.configChangeBusy() === p.eventId">
                      <legend>Secrets needed</legend>
                      @for (s of configPendingSecrets(plan); track s.input.key) {
                        <label class="cfg-secret">
                          <span>{{ s.input.label }} <span class="muted">({{ s.op.name }})</span></span>
                          <input
                            type="password"
                            class="input"
                            autocomplete="off"
                            [placeholder]="'Type ' + s.input.label"
                            [value]="configSecretValue(p.eventId, s.input.key)"
                            (input)="setConfigSecret(p.eventId, s.input.key, $any($event.target).value)"
                          />
                        </label>
                      }
                    </fieldset>
                  }

                  @if (plan.state !== 'OPEN') {
                    <p class="muted cfg-state">Plan state: {{ plan.state.toLowerCase() }}</p>
                  } @else if (rejectingPlanId() === p.eventId) {
                    <div class="cfg-reject">
                      <textarea
                        class="input"
                        rows="2"
                        placeholder="Why do you reject this plan? (optional)"
                        [value]="rejectComment()"
                        (input)="rejectComment.set($any($event.target).value)"
                      ></textarea>
                      <div class="cfg-actions">
                        <button
                          type="button"
                          class="btn btn-secondary btn-sm"
                          [disabled]="drawer.configChangeBusy() === p.eventId"
                          (click)="cancelRejectConfig()"
                        >
                          Back
                        </button>
                        <button
                          type="button"
                          class="btn btn-danger btn-sm"
                          [disabled]="drawer.configChangeBusy() === p.eventId || drawer.busy()"
                          (click)="confirmRejectConfig(p.eventId)"
                        >
                          Reject the plan
                        </button>
                      </div>
                    </div>
                  } @else if (plan.canApply || plan.canReject) {
                    <div class="cfg-actions">
                      <button
                        type="button"
                        class="btn btn-secondary btn-sm"
                        [disabled]="drawer.configChangeBusy() === p.eventId || drawer.busy()"
                        (click)="startRejectConfig(p.eventId)"
                      >
                        Reject
                      </button>
                      @if (plan.canApply) {
                        <button
                          type="button"
                          class="btn btn-primary btn-sm"
                          [disabled]="!canApplyConfig(p.eventId, plan)"
                          (click)="applyConfig(p.eventId, plan)"
                        >
                          {{ drawer.configChangeBusy() === p.eventId ? 'Applying…' : 'Apply' }}
                        </button>
                      }
                    </div>
                  } @else {
                    <p class="muted cfg-state">Only the person this plan was proposed to can apply or reject it.</p>
                  }
                </section>
              } @else {
                <section class="asks case-prompt" [class.confirm]="p.kind === 'CONFIRMATION'" aria-label="Agent input required">
                  <div class="asks-head">
                    {{ p.kind === 'CONFIRMATION' ? 'CONFIRMATION REQUIRED' : 'THE AGENT ASKS' }}
                  </div>
                  @if (p.toolName) {
                    <div class="asks-ticket mono">
                      <b>{{ p.toolName }}</b>
                    </div>
                  }
                  <p class="asks-prompt">{{ p.prompt }}</p>
                  @if (p.inputPreview) {
                    <pre class="case-prompt-args">{{ p.inputPreview }}</pre>
                  }
                  @if (p.options.length > 0) {
                    <div class="row">
                      @for (opt of p.options; track opt) {
                        <button
                          type="button"
                          class="btn btn-sm"
                          [class.btn-primary]="$first"
                          [class.btn-secondary]="!$first"
                          [disabled]="drawer.sending()"
                          (click)="replyToCasePrompt(p, opt)"
                        >
                          {{ opt }}
                        </button>
                      }
                    </div>
                  }
                  @if (p.allowCustomAnswer) {
                    <div class="case-prompt-custom">
                      <input
                        type="text"
                        class="input"
                        [attr.aria-label]="p.kind === 'CONFIRMATION' ? 'Custom confirmation reply' : 'Your answer'"
                        [placeholder]="p.options.length > 0 ? 'Or type a custom answer…' : 'Type your answer…'"
                        [value]="promptDraft(p.eventId)"
                        (input)="setPromptDraft(p.eventId, $any($event.target).value)"
                        (keydown.enter)="submitCasePromptDraft(p)"
                      />
                      <button
                        type="button"
                        class="btn btn-primary btn-sm"
                        [disabled]="!promptDraft(p.eventId).trim() || drawer.sending()"
                        (click)="submitCasePromptDraft(p)"
                      >
                        Reply
                      </button>
                    </div>
                  }
                </section>
              }
            }
            @if (drawer.busy()) {
              <div class="thinking-row muted" role="status">
                <span class="material-icons ico spin" aria-hidden="true">sync</span>
                <span>{{ drawer.feed()?.agentName || 'Supervisor' }} is thinking…</span>
              </div>
            }
          </section>
        }
      </div>

      <ng-template #markdownBlocks let-items>
        @for (b of items; track $index) {
          @if (b.kind === 'list') {
            <ul>
              @for (item of listItems(b); track $index) {
                <li>
                  <ng-container *ngTemplateOutlet="inlineRuns; context: { $implicit: item }" />
                </li>
              }
            </ul>
          } @else if (b.kind === 'table') {
            <div class="md-table-wrap">
              <table class="md-table">
                <thead>
                  <tr>
                    @for (h of tableHeaders(b); track $index) {
                      <th>
                        <ng-container *ngTemplateOutlet="inlineRuns; context: { $implicit: h }" />
                      </th>
                    }
                  </tr>
                </thead>
                <tbody>
                  @for (row of tableRows(b); track $index) {
                    <tr>
                      @for (cell of row; track $index) {
                        <td>
                          <ng-container *ngTemplateOutlet="inlineRuns; context: { $implicit: cell }" />
                        </td>
                      }
                    </tr>
                  }
                </tbody>
              </table>
            </div>
          } @else if (b.kind === 'code') {
            <pre class="md-code"><code>{{ codeText(b) }}</code></pre>
          } @else if (b.kind === 'heading') {
            <p class="md-heading">
              <ng-container *ngTemplateOutlet="inlineRuns; context: { $implicit: headingRuns(b) }" />
            </p>
          } @else {
            <p>
              <ng-container *ngTemplateOutlet="inlineRuns; context: { $implicit: paragraphRuns(b) }" />
            </p>
          }
        }
      </ng-template>

      <ng-template #inlineRuns let-runs>
        @for (r of runs; track $index) {
          @if (r.code) {
            <code>{{ r.text }}</code>
          } @else if (r.bold) {
            <b>{{ r.text }}</b>
          } @else {
            {{ r.text }}
          }
        }
      </ng-template>

      <ng-template #toolGroupCard let-groupId="groupId" let-calls="calls">
        @let summary = toolGroupSummary(calls);
        <div class="tool-group" [class]="'tool-group ' + summary.status">
          <button
            type="button"
            class="tool-group-header"
            (click)="toggleToolGroup(groupId)"
            [attr.aria-expanded]="isToolGroupExpanded(groupId)"
            [title]="summary.detail || summary.label"
          >
            <span class="material-icons ico" [class.spin]="summary.status === 'running'" aria-hidden="true">{{
              summary.status === 'running' ? 'sync' : icon(summary.liveTool ?? calls[0]?.tool ?? '')
            }}</span>
            <span class="tool-group-label">{{ summary.label }}</span>
            <span class="tool-group-count">
              {{ summary.total }} {{ summary.total === 1 ? 'tool' : 'tools' }}
              @if (summary.failed > 0) {
                · {{ summary.failed }} failed
              }
            </span>
            @if (summary.detail) {
              <span class="tool-group-detail">{{ summary.detail }}</span>
            }
            @if (summary.totalDuration; as d) {
              <span class="muted tool-group-duration">{{ d }}</span>
            }
            <span class="tool-group-chevron" aria-hidden="true">{{ isToolGroupExpanded(groupId) ? '▼' : '▶' }}</span>
          </button>

          @if (isToolGroupExpanded(groupId)) {
            <div class="tool-group-calls">
              @for (c of calls; track $index) {
                <ng-container *ngTemplateOutlet="toolPill; context: { $implicit: c }" />
              }
            </div>
          }
        </div>
      </ng-template>

      <ng-template #toolPill let-tc>
        <div class="pill" [class]="'pill ' + tc.status" [title]="tc.summary">
          <span class="material-icons ico" [class.spin]="tc.status === 'running'" aria-hidden="true">{{
            tc.status === 'running' ? 'sync' : icon(tc.tool)
          }}</span>
          <b>{{ tc.tool }}</b>
          <span class="pill-summary">{{ tc.summary }}</span>
          @if (duration(tc.durationMs); as d) {
            <span class="muted">{{ d }}</span>
          }
          @if (tokens(tc.tokens); as t) {
            <span class="muted">{{ t }}</span>
          }
        </div>
      </ng-template>

      <footer class="prompt">
        <div
          class="prompt-resize-handle"
          role="separator"
          aria-orientation="horizontal"
          aria-label="Resize message input height"
          tabindex="0"
          [attr.aria-valuemin]="minPromptHeight"
          [attr.aria-valuemax]="maxPromptHeight"
          [attr.aria-valuenow]="drawer.promptHeight()"
          title="Drag to resize input height (double-click to reset)"
          (pointerdown)="startPromptResize($event)"
          (dblclick)="resetPromptHeight()"
          (keydown.arrowUp)="nudgePromptHeight(24, $event)"
          (keydown.arrowDown)="nudgePromptHeight(-24, $event)"
        ></div>
        <textarea
          class="input prompt-input"
          rows="3"
          [style.height.px]="drawer.promptHeight()"
          aria-label="Message to the supervisor agent"
          placeholder="Ask about the runs, or tell the agent how to sequence..."
          [value]="draft()"
          (input)="draft.set($any($event.target).value)"
          (keydown.control.enter)="send()"
          (keydown.meta.enter)="send()"
        ></textarea>
        <div class="prompt-foot">
          <label class="row nowrap">
            <span class="muted">When busy:</span>
            <select
              class="input"
              aria-label="When the agent is busy"
              [value]="whenBusy()"
              (change)="whenBusy.set($any($event.target).value)"
            >
              <option value="follow-up">Follow up</option>
              <option value="interrupt">Interrupt</option>
            </select>
          </label>
          <label class="row nowrap model">
            <span class="muted">Model:</span>
            <select
              class="input mono"
              aria-label="Model of the supervisor agent"
              [value]="drawer.modelName()"
              (change)="drawer.changeModel($any($event.target).value)"
            >
              @for (m of drawer.availableModels(); track m) {
                <option [value]="m">{{ m }}</option>
              }
            </select>
          </label>
          <button
            type="button"
            class="btn btn-primary btn-sm"
            (click)="send()"
            [disabled]="!draft().trim() || drawer.sending()"
          >
            {{ drawer.sending() ? 'Sending…' : 'Send' }}
          </button>
        </div>
      </footer>
    </aside>
  `,
  styles: `
    :host {
      display: block;
      height: 100%;
      min-width: 0;
    }
    .drawer {
      position: relative;
      display: flex;
      flex-direction: column;
      height: 100%;
      min-height: 0;
      border-left: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      background: var(--color-bg, #f2f2f3);
    }
    .drawer.resizing {
      user-select: none;
    }
    .resize-handle {
      position: absolute;
      top: 0;
      bottom: 0;
      left: -4px;
      z-index: 10;
      width: 8px;
      cursor: col-resize;
      touch-action: none;
      transition: background 120ms ease;
    }
    .resize-handle:hover,
    .resize-handle:focus-visible,
    .drawer.resizing .resize-handle {
      background: color-mix(in srgb, var(--color-accent, #5980a6) 45%, transparent);
      outline: none;
    }
    .drawer-head {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 10px 14px;
      border-bottom: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      font-family: var(--font-heading, monospace);
    }
    .close {
      margin-left: auto;
    }
    .feed {
      flex: 1;
      min-height: 0;
      display: flex;
      flex-direction: column;
      gap: 14px;
      padding: 14px;
      overflow-y: auto;
    }
    .asks {
      padding: 12px 14px;
      border: 1px solid var(--color-accent, #8b5cf6);
      border-left-width: 4px;
      background: color-mix(in srgb, var(--color-accent, #8b5cf6) 8%, transparent);
    }
    .asks-head {
      margin-bottom: 6px;
      color: var(--color-accent-700, #6d3fc4);
      font-family: var(--font-heading, monospace);
      font-size: 11px;
      font-weight: 700;
      letter-spacing: 0.12em;
    }
    .asks-prompt {
      margin: 6px 0 10px;
    }
    .case-prompt.confirm {
      border-color: var(--color-warning, #d99a00);
      background: color-mix(in srgb, var(--color-warning, #d99a00) 9%, transparent);
    }
    .case-prompt.confirm .asks-head {
      color: var(--color-warning, #b47b00);
    }
    .case-prompt-args {
      margin: 0 0 10px;
      padding: 6px 8px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      background: var(--color-bg, #f2f2f3);
      font-family: var(--font-heading, ui-monospace, monospace);
      font-size: 11px;
      white-space: pre-wrap;
      overflow-wrap: anywhere;
    }
    .case-prompt-custom {
      display: flex;
      gap: 6px;
      margin-top: 8px;
    }
    .case-prompt-custom .input {
      flex: 1;
      min-width: 0;
    }
    .cfg-card {
      display: grid;
      gap: 10px;
      padding: 12px 14px;
      border: 1px solid var(--color-accent, #5980a6);
      border-radius: var(--radius-md, 0);
      background: color-mix(in srgb, var(--color-accent, #5980a6) 6%, var(--color-bg, #f2f2f3));
      font-size: 12.5px;
    }
    .cfg-heading {
      display: flex;
      align-items: baseline;
      gap: 8px;
      flex-wrap: wrap;
    }
    .cfg-summary {
      margin: 4px 0 2px;
    }
    .cfg-counts {
      margin: 0;
      font-size: 11px;
    }
    .cfg-problem {
      color: var(--color-error, #ec3013);
      font-weight: 600;
    }
    .cfg-warning {
      margin: 0;
      padding: 6px 8px;
      border-left: 3px solid var(--color-warning, #d99a00);
      background: color-mix(in srgb, var(--color-warning, #d99a00) 10%, transparent);
      font-size: 12px;
    }
    .cfg-ops {
      display: grid;
      gap: 8px;
      margin: 0;
      padding: 0;
      list-style: none;
    }
    .cfg-op {
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      border-radius: var(--radius-sm, 0);
      background: var(--color-surface-muted, rgba(29, 31, 32, 0.04));
      overflow: hidden;
    }
    .cfg-op-head {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
      padding: 6px 8px;
      cursor: pointer;
    }
    .cfg-badge {
      padding: 1px 6px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      border-radius: var(--radius-pill, 0);
      font-size: 10.5px;
      color: var(--color-text-secondary, #5c5c5f);
    }
    .cfg-status {
      margin-left: auto;
      font-size: 11px;
      color: var(--color-text-secondary, #5c5c5f);
    }
    .cfg-status.done {
      color: var(--color-success, #2e9d4a);
    }
    .cfg-status.problem {
      color: var(--color-error, #ec3013);
    }
    .cfg-op-body {
      display: grid;
      gap: 8px;
      padding: 6px 8px 8px;
      border-top: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
    }
    .cfg-fields {
      font-size: 11.5px;
    }
    .cfg-pre {
      font-size: 11px;
      white-space: pre-wrap;
      overflow-wrap: anywhere;
    }
    .cfg-change {
      display: grid;
      gap: 4px;
    }
    .cfg-path {
      width: fit-content;
      font-size: 11px;
    }
    .cfg-diff {
      margin: 0;
      padding: 0;
      list-style: none;
      max-height: 220px;
      overflow: auto;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      background: var(--color-bg, #f2f2f3);
      font-family: var(--font-heading, ui-monospace, monospace);
      font-size: 11px;
      line-height: 1.45;
    }
    .cfg-line {
      display: flex;
      gap: 6px;
      padding: 1px 6px;
      white-space: pre-wrap;
      overflow-wrap: anywhere;
    }
    .cfg-line.added {
      background: color-mix(in srgb, var(--color-success, #2e9d4a) 16%, transparent);
    }
    .cfg-line.removed {
      background: color-mix(in srgb, var(--color-error, #ec3013) 16%, transparent);
    }
    .cfg-line.gap {
      justify-content: center;
      color: var(--color-text-secondary, #5c5c5f);
      font-style: italic;
    }
    .cfg-sign {
      flex: none;
      user-select: none;
      opacity: 0.75;
    }
    .cfg-secrets {
      display: grid;
      gap: 8px;
      margin: 0;
      padding: 8px 10px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
    }
    .cfg-secret {
      display: grid;
      gap: 4px;
      font-size: 12px;
    }
    .cfg-reject {
      display: grid;
      gap: 8px;
    }
    .cfg-actions {
      display: flex;
      justify-content: flex-end;
      gap: 8px;
    }
    .cfg-state {
      margin: 0;
      font-size: 11.5px;
    }
    .entry {
      display: grid;
      gap: 6px;
    }
    .entry-head {
      font-size: 11px;
      letter-spacing: 0.06em;
      text-transform: uppercase;
    }
    .pills {
      display: grid;
      gap: 4px;
    }
    .pill {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 6px;
      padding: 3px 8px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      background: var(--color-surface-muted, rgba(29, 31, 32, 0.04));
      font-family: var(--font-heading, ui-monospace, monospace);
      font-size: 12px;
    }
    .pill.ok .ico,
    .tool-group.ok > .tool-group-header .ico {
      color: var(--color-success, #2e9d4a);
    }
    .pill.held .ico,
    .pill.asked .ico,
    .tool-group.held > .tool-group-header .ico {
      color: var(--color-warning, #d99a00);
    }
    .pill.failed .ico,
    .tool-group.failed > .tool-group-header .ico {
      color: var(--color-error, #ec3013);
    }
    .pill.running .ico,
    .tool-group.running > .tool-group-header .ico {
      color: var(--color-accent, #5980a6);
    }
    .tool-group {
      min-width: 0;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      border-radius: var(--radius-md, 0);
      background: var(--color-surface-muted, rgba(29, 31, 32, 0.04));
      font-family: var(--font-heading, ui-monospace, monospace);
      font-size: 12px;
      overflow: hidden;
    }
    .tool-group-header {
      display: flex;
      align-items: center;
      gap: 7px;
      width: 100%;
      min-width: 0;
      padding: 5px 10px;
      border: none;
      background: transparent;
      color: var(--color-text, #1d1f20);
      font: inherit;
      text-align: left;
      cursor: pointer;
    }
    .tool-group-header:hover {
      background: color-mix(in srgb, var(--color-text, #1d1f20) 5%, transparent);
    }
    .tool-group-label {
      flex-shrink: 0;
      font-weight: 600;
      white-space: nowrap;
    }
    .tool-group-count {
      flex-shrink: 0;
      padding: 1px 6px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      border-radius: var(--radius-pill, 0);
      color: var(--color-text-secondary, #5c5c5f);
      font-size: 11px;
      white-space: nowrap;
    }
    .tool-group-detail {
      flex: 1;
      min-width: 0;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
      color: var(--color-text-secondary, #5c5c5f);
      font-size: 11px;
    }
    .tool-group-duration {
      flex-shrink: 0;
      margin-left: auto;
      font-size: 11px;
      white-space: nowrap;
    }
    .tool-group-chevron {
      flex-shrink: 0;
      margin-left: auto;
      font-size: 10px;
      color: var(--color-text-secondary, #5c5c5f);
    }
    .tool-group-detail ~ .tool-group-duration,
    .tool-group-detail ~ .tool-group-chevron,
    .tool-group-duration ~ .tool-group-chevron {
      margin-left: 0;
    }
    .tool-group-calls {
      display: grid;
      gap: 4px;
      padding: 6px 8px 8px 14px;
      border-top: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      background: var(--color-bg, #f2f2f3);
    }
    .thinking-badge {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 2px 8px;
      border-radius: 999px;
      background: var(--color-accent-100, #eef6ff);
      color: var(--color-accent-800, #2c455d);
      font-size: 11px;
      font-weight: 600;
    }
    .thinking-badge .dot {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: var(--color-accent, #5980a6);
      animation: pulse-dot 1s ease-in-out infinite;
    }
    .thinking-row {
      display: flex;
      align-items: center;
      gap: 6px;
      padding: 4px 2px;
      font-size: 12px;
      font-style: italic;
    }
    .spin {
      animation: spin-ico 1.1s linear infinite;
    }
    @keyframes spin-ico {
      from {
        transform: rotate(0deg);
      }
      to {
        transform: rotate(360deg);
      }
    }
    @keyframes pulse-dot {
      0%,
      100% {
        opacity: 0.35;
      }
      50% {
        opacity: 1;
      }
    }
    .pill-summary {
      overflow-wrap: anywhere;
      color: var(--color-text-secondary, #5c5c5f);
    }
    .narrative p,
    .narrative ul,
    .msg-md p,
    .msg-md ul {
      margin: 4px 0;
    }
    .narrative ul,
    .msg-md ul {
      padding-left: 18px;
    }
    .msg-md {
      display: grid;
      gap: 4px;
      min-width: 0;
      overflow-wrap: anywhere;
      line-height: 1.5;
    }
    .md-heading {
      font-weight: 700;
      margin-top: 8px;
    }
    .md-code {
      margin: 4px 0;
      padding: 8px 10px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      border-radius: var(--radius-sm, 0);
      background: var(--color-surface-muted, rgba(29, 31, 32, 0.05));
      font-size: 11.5px;
      overflow-x: auto;
    }
    .md-table-wrap {
      overflow-x: auto;
      margin: 4px 0;
    }
    .md-table {
      width: 100%;
      border-collapse: collapse;
      font-size: 12px;
    }
    .md-table th,
    .md-table td {
      padding: 4px 8px;
      border: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      text-align: left;
      vertical-align: top;
    }
    .md-table th {
      background: var(--color-surface-muted, rgba(29, 31, 32, 0.06));
      font-family: var(--font-heading, ui-monospace, monospace);
      font-size: 11px;
      font-weight: 600;
    }
    .chat {
      display: grid;
      gap: 8px;
      padding-top: 10px;
      border-top: 1px dashed var(--color-divider, rgba(29, 31, 32, 0.16));
    }
    .msg {
      display: grid;
      gap: 2px;
      min-width: 0;
      overflow-wrap: anywhere;
    }
    .msg.user .msg-text {
      white-space: pre-wrap;
      padding: 6px 10px;
      border-radius: var(--radius-sm, 0);
      background: var(--color-accent-100, #eef6ff);
    }
    .msg-role {
      font-size: 11px;
      letter-spacing: 0.06em;
      text-transform: uppercase;
    }
    .empty-feed {
      margin: 0;
    }
    .prompt {
      position: relative;
      flex: none;
      display: grid;
      gap: 8px;
      padding: 12px 14px;
      border-top: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      background: var(--color-bg, #f2f2f3);
    }
    .prompt-resize-handle {
      position: absolute;
      top: -4px;
      right: 0;
      left: 0;
      z-index: 5;
      height: 8px;
      cursor: row-resize;
      touch-action: none;
      transition: background 120ms ease;
    }
    .prompt-resize-handle::after {
      content: '';
      position: absolute;
      top: 3px;
      left: 50%;
      width: 36px;
      height: 2px;
      transform: translateX(-50%);
      border-radius: 2px;
      background: var(--color-divider, rgba(29, 31, 32, 0.25));
    }
    .prompt-resize-handle:hover,
    .prompt-resize-handle:focus-visible,
    .drawer.resizing .prompt-resize-handle {
      background: color-mix(in srgb, var(--color-accent, #5980a6) 35%, transparent);
      outline: none;
    }
    .prompt-input {
      width: 100%;
      min-height: 56px;
      max-height: 50vh;
      overflow-y: auto;
      resize: vertical;
    }
    .prompt-foot {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 8px 10px;
    }
    .prompt-foot select {
      width: auto;
    }
    .model {
      margin-left: auto;
    }
    @media (max-width: 960px) {
      .drawer {
        position: fixed;
        top: 0;
        right: 0;
        z-index: 20;
        width: min(var(--drawer-width, 420px), 100vw);
        height: 100vh;
        box-shadow: -8px 0 24px rgba(0, 0, 0, 0.18);
      }
    }
  `,
})
export class SupervisorDrawerComponent implements OnDestroy {
  protected readonly drawer = inject(SupervisorDrawerService)
  protected readonly draft = signal('')
  protected readonly whenBusy = signal<'follow-up' | 'interrupt'>('follow-up')
  protected readonly resizing = signal(false)
  protected readonly minWidth = MIN_DRAWER_WIDTH
  protected readonly maxWidth = MAX_DRAWER_WIDTH
  protected readonly minPromptHeight = MIN_PROMPT_HEIGHT
  protected readonly maxPromptHeight = MAX_PROMPT_HEIGHT

  /** Ids of the tool groups the user expanded (collapsed by default). */
  protected readonly expandedToolGroups = signal<Set<string>>(new Set())
  /** Free-text drafts keyed by open casePrompt eventId. */
  private readonly promptDrafts = signal<Record<string, string>>({})
  /** Secret inputs keyed by `<questionId>:<secretKey>` for open CONFIG_CHANGE cards. */
  private readonly configSecrets = signal<Record<string, string>>({})
  protected readonly rejectingPlanId = signal<string | null>(null)
  protected readonly rejectComment = signal('')

  @ViewChild('feedContainer') private feedContainer?: ElementRef<HTMLElement>
  private stickToBottom = true
  private lastSignature = ''

  private cleanupResize: (() => void) | null = null

  /** The feed, newest first, as the service answers it. */
  protected readonly entries = computed(() => this.drawer.feed()?.entries ?? [])
  protected readonly messages = computed(() => this.drawer.feed()?.messages ?? [])
  /** Conversation messages with consecutive tool calls folded into expandable groups. */
  protected readonly chatItems = computed<SupervisorChatItem[]>(() => groupSupervisorMessages(this.messages()))

  protected readonly icon = toolCallIcon
  protected readonly duration = formatDuration
  protected readonly tokens = formatTokens

  constructor() {
    effect(() => {
      const msgs = this.messages()
      const prompts = this.drawer.casePrompts()
      const busy = this.drawer.busy()
      const last = msgs[msgs.length - 1]
      const sig = `${msgs.length}:${last?.id ?? ''}:${last?.toolCall?.status ?? ''}:${prompts.length}:${prompts[prompts.length - 1]?.eventId ?? ''}:${busy}`
      if (sig !== this.lastSignature) {
        this.lastSignature = sig
        if (this.stickToBottom) {
          queueMicrotask(() => this.scrollToBottom())
        }
      }
    })
  }

  protected trackChatItem(item: SupervisorChatItem): string {
    switch (item.kind) {
      case 'message':
        return item.message.id
      case 'tool':
        // Same key as the group that starts with this call, so the row survives a second call joining it.
        return supervisorToolRunKey(item.message.id)
      case 'toolGroup':
        return item.groupId
    }
  }

  protected toggleToolGroup(groupId: string): void {
    this.expandedToolGroups.update((set) => {
      const next = new Set(set)
      if (next.has(groupId)) {
        next.delete(groupId)
      } else {
        next.add(groupId)
      }
      return next
    })
  }

  protected isToolGroupExpanded(groupId: string): boolean {
    return this.expandedToolGroups().has(groupId)
  }

  protected toolGroupSummary(calls: SupervisorToolCall[]): SupervisorToolGroupSummary {
    return summarizeSupervisorToolGroup(calls)
  }

  protected onFeedScroll(): void {
    const el = this.feedContainer?.nativeElement
    if (!el) return
    const distanceFromBottom = el.scrollHeight - el.scrollTop - el.clientHeight
    this.stickToBottom = distanceFromBottom <= 60
  }

  private scrollToBottom(): void {
    const el = this.feedContainer?.nativeElement
    if (!el) return
    el.scrollTop = el.scrollHeight
  }

  protected blocks(entry: SupervisorEntry): NarrativeBlock[] {
    return narrativeBlocks(entry.narrative)
  }

  protected textBlocks(content: string): NarrativeBlock[] {
    return narrativeBlocks(content)
  }

  protected listItems(block: NarrativeBlock): NarrativeRun[][] {
    return block.kind === 'list' ? block.items : []
  }

  protected paragraphRuns(block: NarrativeBlock): NarrativeRun[] {
    return block.kind === 'paragraph' ? block.runs : []
  }

  protected headingRuns(block: NarrativeBlock): NarrativeRun[] {
    return block.kind === 'heading' ? block.runs : []
  }

  protected tableHeaders(block: NarrativeBlock): NarrativeRun[][] {
    return block.kind === 'table' ? block.headers : []
  }

  protected tableRows(block: NarrativeBlock): NarrativeRun[][][] {
    return block.kind === 'table' ? block.rows : []
  }

  protected codeText(block: NarrativeBlock): string {
    return block.kind === 'code' ? block.code : ''
  }

  protected promptDraft(eventId: string): string {
    return this.promptDrafts()[eventId] ?? ''
  }

  protected setPromptDraft(eventId: string, value: string): void {
    this.promptDrafts.update((cur) => ({ ...cur, [eventId]: value }))
  }

  protected replyToCasePrompt(prompt: SupervisorCasePrompt, answer: string): void {
    const clean = answer.trim()
    if (!clean) return
    this.stickToBottom = true
    const answerToEventId = prompt.kind === 'QUESTION' ? prompt.eventId : undefined
    this.drawer.send(
      clean,
      this.whenBusy(),
      () => {
        this.promptDrafts.update((cur) => {
          const next = { ...cur }
          delete next[prompt.eventId]
          return next
        })
        queueMicrotask(() => this.scrollToBottom())
      },
      answerToEventId
    )
  }

  protected submitCasePromptDraft(prompt: SupervisorCasePrompt): void {
    this.replyToCasePrompt(prompt, this.promptDraft(prompt.eventId))
  }

  protected configCounts(plan: ConfigChangeView): { pending: number; done: number; blocked: number } {
    const ops = plan.operations ?? []
    return {
      pending: ops.filter((op) => op.status === 'PENDING').length,
      done: ops.filter((op) => op.status === 'APPLIED' || op.status === 'ALREADY_APPLIED').length,
      blocked: ops.filter((op) => op.status === 'CONFLICT' || op.status === 'NOT_VISIBLE').length,
    }
  }

  protected configActionLabel(op: ConfigOperationView): string {
    const kind =
      op.kind === 'AI_PROVIDER'
        ? 'AI provider'
        : op.kind === 'AI_MODEL'
          ? 'AI model'
          : op.kind.replace('_', ' ').toLowerCase()
    const text = `${op.action.toLowerCase()} ${kind}`
    return text.charAt(0).toUpperCase() + text.slice(1)
  }

  protected configScopeLabel(op: ConfigOperationView): string {
    if (op.affects === 'CALLER_ONLY') return 'Only you'
    if (op.affects === 'PLATFORM') return 'Whole platform'
    return op.namespaceName ? `Members of ${op.namespaceName}` : 'Namespace members'
  }

  protected configStatusLabel(op: ConfigOperationView): string {
    switch (op.status) {
      case 'PENDING':
        return 'To apply'
      case 'APPLIED':
      case 'ALREADY_APPLIED':
        return 'Applied'
      case 'CONFLICT':
        return 'Changed since proposed'
      default:
        return 'Not visible'
    }
  }

  protected configFields(op: ConfigOperationView): { key: string; text: string; block: boolean }[] {
    return Object.entries(op.value ?? {}).map(([key, val]) => {
      const text = this.formatConfigVal(val)
      const block = (typeof val === 'object' && val !== null) || text.includes('\n')
      return { key, text, block }
    })
  }

  protected configDiffRows(change: ConfigFieldChange): DiffRow[] {
    const beforeText = change.before === undefined || change.before === null ? null : this.formatConfigVal(change.before)
    const afterText = change.remove ? null : this.formatConfigVal(change.after)
    if (beforeText === null && afterText === null) return [{ kind: 'context', text: '—' }]
    return diffLines(beforeText, afterText)
  }

  protected configPendingSecrets(plan: ConfigChangeView): { op: ConfigOperationView; input: ConfigSecretInput }[] {
    return (plan.operations ?? [])
      .filter((op) => op.status === 'PENDING')
      .flatMap((op) => (op.secretInputs ?? []).map((input) => ({ op, input })))
  }

  protected configSecretValue(questionId: string, key: string): string {
    return this.configSecrets()[`${questionId}:${key}`] ?? ''
  }

  protected setConfigSecret(questionId: string, key: string, value: string): void {
    this.configSecrets.update((cur) => ({ ...cur, [`${questionId}:${key}`]: value }))
  }

  protected canApplyConfig(questionId: string, plan: ConfigChangeView): boolean {
    if (!plan.canApply || this.drawer.configChangeBusy() === questionId || this.drawer.busy()) return false
    return this.configPendingSecrets(plan).every((s) => !!this.configSecretValue(questionId, s.input.key).trim())
  }

  protected applyConfig(questionId: string, plan: ConfigChangeView): void {
    if (!this.canApplyConfig(questionId, plan)) return
    const secrets: Record<string, string> = {}
    for (const s of this.configPendingSecrets(plan)) {
      secrets[s.input.key] = this.configSecretValue(questionId, s.input.key)
    }
    this.stickToBottom = true
    this.drawer.applyConfigChange(questionId, plan.planHash, secrets, () => {
      this.configSecrets.update((cur) => {
        const next: Record<string, string> = {}
        for (const [k, v] of Object.entries(cur)) {
          if (!k.startsWith(`${questionId}:`)) next[k] = v
        }
        return next
      })
      queueMicrotask(() => this.scrollToBottom())
    })
  }

  protected startRejectConfig(questionId: string): void {
    this.rejectingPlanId.set(questionId)
    this.rejectComment.set('')
  }

  protected cancelRejectConfig(): void {
    this.rejectingPlanId.set(null)
    this.rejectComment.set('')
  }

  protected confirmRejectConfig(questionId: string): void {
    this.stickToBottom = true
    this.drawer.rejectConfigChange(questionId, this.rejectComment(), () => {
      this.rejectingPlanId.set(null)
      this.rejectComment.set('')
      queueMicrotask(() => this.scrollToBottom())
    })
  }

  private formatConfigVal(value: unknown): string {
    if (value === undefined || value === null) return '—'
    if (typeof value === 'string') return value
    if (typeof value === 'number' || typeof value === 'boolean') return String(value)
    return JSON.stringify(value, null, 2)
  }

  protected send(): void {
    this.stickToBottom = true
    this.drawer.send(this.draft(), this.whenBusy(), () => {
      this.draft.set('')
      queueMicrotask(() => this.scrollToBottom())
    })
  }

  protected startResize(event: PointerEvent): void {
    if (event.button !== 0) return
    event.preventDefault()
    this.stopResize()
    this.resizing.set(true)

    const onMove = (e: PointerEvent): void => {
      this.drawer.setWidth(window.innerWidth - e.clientX)
    }
    const onUp = (): void => {
      this.stopResize()
    }

    window.addEventListener('pointermove', onMove)
    window.addEventListener('pointerup', onUp)
    window.addEventListener('pointercancel', onUp)
    this.cleanupResize = () => {
      window.removeEventListener('pointermove', onMove)
      window.removeEventListener('pointerup', onUp)
      window.removeEventListener('pointercancel', onUp)
      this.resizing.set(false)
    }
  }

  protected resetWidth(): void {
    this.drawer.setWidth(DEFAULT_DRAWER_WIDTH)
  }

  protected nudgeWidth(delta: number, event: Event): void {
    event.preventDefault()
    this.drawer.setWidth(this.drawer.width() + delta)
  }

  protected startPromptResize(event: PointerEvent): void {
    if (event.button !== 0) return
    event.preventDefault()
    this.stopResize()
    this.resizing.set(true)

    const startY = event.clientY
    const startHeight = this.drawer.promptHeight()
    const onMove = (e: PointerEvent): void => {
      this.drawer.setPromptHeight(startHeight + (startY - e.clientY))
    }
    const onUp = (): void => {
      this.stopResize()
    }

    window.addEventListener('pointermove', onMove)
    window.addEventListener('pointerup', onUp)
    window.addEventListener('pointercancel', onUp)
    this.cleanupResize = () => {
      window.removeEventListener('pointermove', onMove)
      window.removeEventListener('pointerup', onUp)
      window.removeEventListener('pointercancel', onUp)
      this.resizing.set(false)
    }
  }

  protected resetPromptHeight(): void {
    this.drawer.setPromptHeight(DEFAULT_PROMPT_HEIGHT)
  }

  protected nudgePromptHeight(delta: number, event: Event): void {
    event.preventDefault()
    this.drawer.setPromptHeight(this.drawer.promptHeight() + delta)
  }

  ngOnDestroy(): void {
    this.stopResize()
  }

  private stopResize(): void {
    this.cleanupResize?.()
    this.cleanupResize = null
  }
}
