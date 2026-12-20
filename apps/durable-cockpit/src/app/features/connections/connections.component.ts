import { SlicePipe } from '@angular/common'
import { ChangeDetectionStrategy, Component, DestroyRef, computed, inject, signal } from '@angular/core'
import { FormsModule } from '@angular/forms'
import {
  BlueprintDirective,
  EmptyStateComponent,
  SectionHeaderComponent,
  SpinnerComponent,
} from '@whoz-oss/design-system'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import { unlisted } from '../../core/lists'
import { Connection, ConnectionsView, NamespaceOption, ToolDescription, ToolResult } from '../../core/models'
import { NamespaceStore } from '../../core/namespace'
import { statusClass } from '../../shared/pills'

// Refresh watcher
const WAIT_MS = 150_000
const CHECK_EVERY_MS = 2_000

/**
 * Datadog and Jira, connected once per user through AgentOS: the Connect button opens the provider's
 * consent page, AgentOS stores the token and refreshes it, and every sweep and ticket reuses it.
 * The tools section shows what the MCP servers expose and lets you run one to see its raw answer.
 */
@Component({
  selector: 'dc-connections',
  imports: [FormsModule, SlicePipe, SectionHeaderComponent, EmptyStateComponent, SpinnerComponent, BlueprintDirective],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <ds-section-header
      class="section"
      title="Connections"
      description="Datadog, Jira, GitHub, Slack and the judge are reached through AgentOS with your own connections: connect once, every check and ticket reuses it. Integration names are set on the Admin page."
    />

    <section class="card stack ns">
      <div class="field">
        <label for="connections-namespace">AgentOS namespace</label>
        <div class="row nowrap">
          @if (namespaces().length > 0) {
            <select
              id="connections-namespace"
              class="input"
              [ngModel]="namespace()"
              (ngModelChange)="pickNamespace($event)"
            >
              <option value="">Select a namespace…</option>
              @for (ns of namespaces(); track ns.id) {
                <option [value]="ns.id">{{ ns.name }}</option>
              }
              @if (unlistedNamespace(); as current) {
                <option [value]="current">{{ current }}</option>
              }
            </select>
          } @else {
            <input
              id="connections-namespace"
              class="input"
              [ngModel]="namespace()"
              (ngModelChange)="draft.set($event)"
              (keyup.enter)="useNamespace()"
              placeholder="Namespace id (UUID)"
            />
          }
          <button type="button" class="btn btn-secondary" (click)="useNamespace()" [disabled]="loading()">
            {{ loading() ? 'Checking…' : 'Check' }}
          </button>
        </div>
        <small>The namespace whose Atlassian and Datadog integrations coday-durable uses, as you (its user).</small>
      </div>
    </section>

    @if (error()) {
      <div class="alert" role="alert">{{ error() }}</div>
    }

    @if (view(); as v) {
      @if (v.githubIntegration; as github) {
        <div class="note" role="note">
          GitHub (<span class="mono">{{ github }}</span
          >, read-only) is read with <b>your</b> <span class="mono">GITHUB_TOKEN</span> Auth Setting: an external
          credential created in AgentOS, not from this page, and allowed to read the repository. The integration must be
          installed in the namespace and granted to the coday-durable app; after changing either, AgentOS has to reload
          it (restart for the app grant).
        </div>
      }
      <div class="grid">
        @for (c of v.connections; track c.integration) {
          <article class="card-blueprint stack" dsBlueprint>
            <div class="row">
              <b>{{ roleOf(v, c) }}</b>
              <span [class]="pillClass(c)">{{ statusLabel(c) }}</span>
            </div>
            <div class="muted">
              Integration <span class="mono">{{ c.integration }}</span>
              @if (c.authSettingName) {
                · auth setting <span class="mono">{{ c.authSettingName }}</span>
                @if (c.authType) {
                  ({{ c.authType }})
                }
              }
            </div>
            @if (c.status === 'CONNECTED' && c.expiresAt) {
              <div class="muted">Token valid until {{ c.expiresAt | slice: 0 : 16 }} UTC, refreshed on use.</div>
            }
            @if (c.status !== 'CONNECTED' && c.detail) {
              <div class="muted">{{ c.detail }}</div>
            }
            @if (waiting() === c.integration) {
              <div class="row muted" role="status">
                <ds-spinner size="sm" label="Waiting for the consent" />
                Waiting for the consent in the popup…
              </div>
            }
            <div class="row">
              @if (c.canAuthorize || (c.status === 'CONNECTED' && isOAuth(c))) {
                <button
                  class="btn"
                  [class.btn-primary]="c.status !== 'CONNECTED'"
                  [class.btn-secondary]="c.status === 'CONNECTED'"
                  (click)="connect(c)"
                  [disabled]="waiting() !== null"
                >
                  {{ c.status === 'CONNECTED' ? 'Reconnect' : 'Connect' }}
                </button>
              }
              @if (c.status === 'CONNECTED' || c.status === 'NOT_NEEDED') {
                <button class="btn btn-secondary" (click)="toggleTools(c)">
                  {{ toolsOf() === c.integration ? 'Hide tools' : 'Tools' }}
                </button>
              }
            </div>
          </article>
        }
      </div>

      @if (toolsOf(); as integration) {
        <section class="card stack">
          <h2>{{ integration }} tools</h2>
          @if (tools().length === 0) {
            @if (toolsLoading()) {
              <div class="empty"><ds-spinner size="md" label="Loading tools" /></div>
            } @else {
              <ds-empty-state icon="build" title="No granted tool listed" />
            }
          }
          @for (t of tools(); track t.name) {
            <details>
              <summary>
                <span class="mono">{{ t.name }}</span>
              </summary>
              <p class="muted">{{ t.description }}</p>
              <pre>{{ pretty(t.inputSchema) }}</pre>
            </details>
          }
          @if (tools().length > 0) {
            <h3>Try a tool</h3>
            <label class="field">
              Tool
              <select class="input" [ngModel]="probeTool()" (ngModelChange)="probeTool.set($event)">
                @for (t of tools(); track t.name) {
                  <option [value]="t.name">{{ t.name }}</option>
                }
              </select>
            </label>
            <label class="field">
              Payload (JSON)
              <textarea
                class="input"
                rows="4"
                [ngModel]="probePayload()"
                (ngModelChange)="probePayload.set($event)"
              ></textarea>
            </label>
            <div class="row">
              <button class="btn btn-secondary" (click)="probe()" [disabled]="probing()">
                {{ probing() ? 'Running…' : 'Run' }}
              </button>
            </div>
            @if (probeResult(); as r) {
              <div class="row">
                <span [class]="resultClass(r.success)">
                  {{ r.success ? 'Success' : r.errorType || 'Failed' }}
                </span>
              </div>
              <pre>{{ r.success ? r.output : r.errorMessage || r.output }}</pre>
            }
          }
        </section>
      }
    } @else if (loading()) {
      <div class="empty"><ds-spinner size="lg" label="Checking the connections" /></div>
    } @else if (!error()) {
      <div class="card">
        <ds-empty-state
          icon="link"
          title="No namespace checked yet"
          hint="Enter the AgentOS namespace id above to see the state of the Datadog and Jira connections."
        />
      </div>
    }
  `,
  styles: `
    .ns {
      margin-bottom: 16px;
    }
    .ns .row input,
    .ns .row select {
      flex: 1;
      min-width: 0;
    }
    .grid {
      margin-bottom: 16px;
    }
    pre {
      max-height: 420px;
      padding: 10px;
      border-radius: var(--radius-md, 0);
      background: var(--color-surface-muted, rgba(29, 31, 32, 0.04));
      overflow-x: auto;
    }
    summary {
      padding: 4px 0;
      cursor: pointer;
    }
    textarea {
      font-family: var(--font-heading, monospace);
    }
  `,
})
export class ConnectionsComponent {
  private readonly api = inject(DurableApiService)
  private readonly store = inject(NamespaceStore)
  private readonly destroyRef = inject(DestroyRef)

  protected readonly namespace = this.store.namespaceId
  protected readonly draft = signal(this.store.namespaceId())
  /** The AgentOS namespaces the user can read; empty (not loaded, or AgentOS unreachable) = the field stays a text input. */
  protected readonly namespaces = signal<NamespaceOption[]>([])
  protected readonly unlistedNamespace = computed(() => unlisted(this.namespace(), this.namespaces()))
  protected readonly view = signal<ConnectionsView | null>(null)
  protected readonly loading = signal(false)
  protected readonly error = signal<string | null>(null)
  protected readonly waiting = signal<string | null>(null)

  protected readonly toolsOf = signal<string | null>(null)
  protected readonly tools = signal<ToolDescription[]>([])
  protected readonly toolsLoading = signal(false)
  protected readonly probeTool = signal('')
  protected readonly probePayload = signal('{}')
  protected readonly probing = signal(false)
  protected readonly probeResult = signal<ToolResult | null>(null)

  private waitTimer: ReturnType<typeof setInterval> | null = null

  constructor() {
    this.api.namespaces().subscribe((list) => this.namespaces.set(list))
    if (this.namespace()) this.load()
    this.destroyRef.onDestroy(() => this.stopWaiting())
  }

  /** A namespace picked in the list is checked right away: no Check click needed. */
  protected pickNamespace(id: string): void {
    this.draft.set(id)
    if (id) this.useNamespace()
  }

  protected useNamespace(): void {
    this.store.set(this.draft())
    this.toolsOf.set(null)
    this.load()
  }

  protected load(quiet = false): void {
    const namespaceId = this.namespace()
    if (!namespaceId) {
      this.error.set('Enter the AgentOS namespace id first.')
      return
    }
    if (!quiet) this.loading.set(true)
    this.api.connections(namespaceId).subscribe({
      next: (v) => {
        this.loading.set(false)
        this.error.set(null)
        this.view.set(v)
        const pending = this.waiting()
        if (pending && v.connections.some((c) => c.integration === pending && c.status === 'CONNECTED'))
          this.stopWaiting()
      },
      error: (e) => {
        this.loading.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  /** The popup is opened before the request (in the click) so the browser does not block it. */
  protected connect(c: Connection): void {
    const popup = window.open('', 'durable-oauth', 'width=620,height=760')
    this.error.set(null)
    this.api.authorize(c.integration, this.namespace()).subscribe({
      next: (start) => {
        if (!start.authorizationUrl) {
          popup?.close()
          this.error.set(start.error ?? 'The authorization could not start.')
          return
        }
        if (popup) popup.location.href = start.authorizationUrl
        else window.open(start.authorizationUrl, '_blank')
        this.startWaiting(c.integration)
      },
      error: (e) => {
        popup?.close()
        this.error.set(errorMessage(e))
      },
    })
  }

  private startWaiting(integration: string): void {
    this.stopWaiting()
    this.waiting.set(integration)
    const until = Date.now() + WAIT_MS
    this.waitTimer = setInterval(() => {
      if (Date.now() > until) {
        this.stopWaiting()
        this.error.set(`No ${integration} connection received: the consent was not completed in time. Try again.`)
        return
      }
      this.load(true)
    }, CHECK_EVERY_MS)
  }

  private stopWaiting(): void {
    if (this.waitTimer) clearInterval(this.waitTimer)
    this.waitTimer = null
    this.waiting.set(null)
  }

  protected toggleTools(c: Connection): void {
    if (this.toolsOf() === c.integration) {
      this.toolsOf.set(null)
      return
    }
    this.toolsOf.set(c.integration)
    this.tools.set([])
    this.probeResult.set(null)
    this.toolsLoading.set(true)
    this.api.connectionTools(c.integration, this.namespace()).subscribe({
      next: (tools) => {
        this.toolsLoading.set(false)
        this.tools.set(tools)
        this.probeTool.set(tools[0]?.name ?? '')
      },
      error: (e) => {
        this.toolsLoading.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  protected probe(): void {
    let payload: Record<string, unknown>
    try {
      payload = JSON.parse(this.probePayload() || '{}')
    } catch {
      this.error.set('The payload is not valid JSON.')
      return
    }
    this.probing.set(true)
    this.probeResult.set(null)
    this.api.probe(this.namespace(), this.probeTool(), payload).subscribe({
      next: (r) => {
        this.probing.set(false)
        this.probeResult.set(r)
      },
      error: (e) => {
        this.probing.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  protected roleOf(v: ConnectionsView, c: Connection): string {
    if (c.integration === v.datadogIntegration) return 'Datadog — dashboards and log checks'
    if (c.integration === v.jiraIntegration) return 'Jira — tickets (source and finding tickets)'
    if (v.githubIntegration && c.integration === v.githubIntegration)
      return 'GitHub — issues and Actions runs (read-only)'
    if (v.slackIntegration && c.integration === v.slackIntegration) return 'Slack — channel notifications'
    if (v.judgeIntegration && c.integration === v.judgeIntegration)
      return 'Judge (jev) — log criticality and "complete enough?" via Requesty / System One'
    if (v.factoryIntegration && c.integration === v.factoryIntegration) return 'Factory — workflow runs & execution'
    if (v.factoryAuthoringIntegration && c.integration === v.factoryAuthoringIntegration)
      return 'Factory — workflow definitions registry'
    return c.integration
  }

  protected statusLabel(c: Connection): string {
    switch (c.status) {
      case 'CONNECTED':
        return 'Connected'
      case 'AUTHORIZATION_REQUIRED':
        return 'Not connected'
      case 'NOT_NEEDED':
        return 'No auth needed'
      default:
        return 'Not configured'
    }
  }

  /** Semantic tones: success when usable, warning when the user has to connect, error when not configured. */
  protected pillClass(c: Connection): string {
    return statusClass(
      c.status === 'CONNECTED' || c.status === 'NOT_NEEDED' ? 'ok' : c.status === 'NOT_CONFIGURED' ? 'bad' : 'warn'
    )
  }

  protected resultClass(success: boolean): string {
    return statusClass(success ? 'ok' : 'bad')
  }

  protected isOAuth(c: Connection): boolean {
    return (c.authType ?? '').startsWith('OAUTH')
  }

  protected pretty(schema: string): string {
    try {
      return JSON.stringify(JSON.parse(schema), null, 2)
    } catch {
      return schema
    }
  }
}
