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
import { DatePipe } from '@angular/common'
import {
  DEFAULT_DRAWER_WIDTH,
  MAX_DRAWER_WIDTH,
  MIN_DRAWER_WIDTH,
  SupervisorDrawerService,
} from './supervisor-drawer.service'
import { NarrativeBlock, NarrativeRun, formatDuration, formatTokens, narrativeBlocks, toolCallIcon } from './narrative'
import { SupervisorEntry } from '../../core/models'

/**
 * The right-hand Agent drawer: what the supervisor did (compact tool call pills, then the narrative of the latest sweep), the `THE AGENT ASKS`
 * cards waiting for an answer, the conversation, and the prompt bar. It sits beside the page (split view), not over it.
 */
@Component({
  selector: 'dc-supervisor-drawer',
  imports: [DatePipe],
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
            <div class="pills">
              @for (c of e.toolCalls; track $index) {
                <span class="pill" [class]="'pill ' + c.status" [title]="c.summary">
                  <span class="material-icons ico" aria-hidden="true">{{ icon(c.tool) }}</span>
                  <b>{{ c.tool }}</b>
                  <span class="pill-summary">{{ c.summary }}</span>
                  @if (duration(c.durationMs); as d) {
                    <span class="muted">{{ d }}</span>
                  }
                  @if (tokens(c.tokens); as t) {
                    <span class="muted">{{ t }}</span>
                  }
                </span>
              }
            </div>
            @if (e.narrative) {
              <div class="narrative">
                @for (b of blocks(e); track $index) {
                  @if (b.kind === 'list') {
                    <ul>
                      @for (item of listItems(b); track $index) {
                        <li>
                          @for (r of item; track $index) {
                            @if (r.bold) {
                              <b>{{ r.text }}</b>
                            } @else {
                              {{ r.text }}
                            }
                          }
                        </li>
                      }
                    </ul>
                  } @else {
                    <p>
                      @for (r of paragraphRuns(b); track $index) {
                        @if (r.bold) {
                          <b>{{ r.text }}</b>
                        } @else {
                          {{ r.text }}
                        }
                      }
                    </p>
                  }
                }
              </div>
            }
          </section>
        } @empty {
          @if (drawer.questions().length === 0) {
            <p class="muted empty-feed">Nothing yet. The supervisor reports here once a watch in mode Fix has swept.</p>
          }
        }

        @if (messages().length > 0 || drawer.busy()) {
          <section class="chat" aria-label="Conversation">
            @for (m of messages(); track m.id) {
              @if (m.role === 'tool' && m.toolCall; as tc) {
                <div class="pill tool-msg" [class]="'pill tool-msg ' + tc.status" [title]="tc.summary">
                  <span class="material-icons ico" [class.spin]="tc.status === 'running'" aria-hidden="true">{{
                    tc.status === 'running' ? 'sync' : icon(tc.tool)
                  }}</span>
                  <b>{{ tc.tool }}</b>
                  <span class="pill-summary">{{ tc.summary }}</span>
                  @if (duration(tc.durationMs); as d) {
                    <span class="muted">{{ d }}</span>
                  }
                </div>
              } @else {
                <div class="msg" [class]="'msg ' + m.role">
                  <span class="msg-role muted">{{
                    m.role === 'user' ? 'You' : m.role === 'agent' ? 'Agent' : 'Supervisor'
                  }}</span>
                  <span class="msg-text">{{ m.content }}</span>
                </div>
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

      <footer class="prompt">
        <textarea
          class="input"
          rows="3"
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
          <button class="btn btn-primary btn-sm" (click)="send()" [disabled]="!draft().trim() || drawer.sending()">
            {{ drawer.sending() ? 'Sending…' : 'Send' }}
          </button>
        </div>
      </footer>
    </aside>
  `,
  styles: `
    :host {
      display: block;
    }
    .drawer {
      position: sticky;
      top: 61px;
      display: flex;
      flex-direction: column;
      height: calc(100vh - 61px);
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
    .pill.ok .ico {
      color: var(--color-success, #2e9d4a);
    }
    .pill.held .ico,
    .pill.asked .ico {
      color: var(--color-warning, #d99a00);
    }
    .pill.failed .ico {
      color: var(--color-error, #ec3013);
    }
    .pill.running .ico {
      color: var(--color-accent, #5980a6);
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
    .narrative ul {
      margin: 4px 0;
    }
    .narrative ul {
      padding-left: 18px;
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
      overflow-wrap: anywhere;
      white-space: pre-wrap;
    }
    .msg-role {
      font-size: 11px;
      letter-spacing: 0.06em;
      text-transform: uppercase;
    }
    .msg.user .msg-text {
      padding: 6px 10px;
      background: var(--color-accent-100, #eef6ff);
    }
    .empty-feed {
      margin: 0;
    }
    .prompt {
      display: grid;
      gap: 8px;
      padding: 12px 14px;
      border-top: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
    }
    .prompt textarea {
      width: 100%;
    }
    .prompt-foot {
      display: flex;
      align-items: center;
      gap: 10px;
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

  @ViewChild('feedContainer') private feedContainer?: ElementRef<HTMLElement>
  private stickToBottom = true
  private lastSignature = ''

  private cleanupResize: (() => void) | null = null

  /** The feed, newest first, as the service answers it. */
  protected readonly entries = computed(() => this.drawer.feed()?.entries ?? [])
  protected readonly messages = computed(() => this.drawer.feed()?.messages ?? [])

  protected readonly icon = toolCallIcon
  protected readonly duration = formatDuration
  protected readonly tokens = formatTokens

  constructor() {
    effect(() => {
      const msgs = this.messages()
      const busy = this.drawer.busy()
      const last = msgs[msgs.length - 1]
      const sig = `${msgs.length}:${last?.id ?? ''}:${last?.toolCall?.status ?? ''}:${busy}`
      if (sig !== this.lastSignature) {
        this.lastSignature = sig
        if (this.stickToBottom) {
          queueMicrotask(() => this.scrollToBottom())
        }
      }
    })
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

  protected listItems(block: NarrativeBlock): NarrativeRun[][] {
    return block.kind === 'list' ? block.items : []
  }

  protected paragraphRuns(block: NarrativeBlock): NarrativeRun[] {
    return block.kind === 'paragraph' ? block.runs : []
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

  ngOnDestroy(): void {
    this.stopResize()
  }

  private stopResize(): void {
    this.cleanupResize?.()
    this.cleanupResize = null
  }
}
