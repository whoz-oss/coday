import { ChangeDetectionStrategy, Component, DestroyRef, OnDestroy, computed, inject, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router'
import { ThemePickerComponent } from '@whoz-oss/design-system'
import { DurableApiService } from './core/durable-api.service'
import { ModuleManifest } from './core/models'
import { RoleService } from './core/role'
import { statusClass } from './shared/pills'
import { SupervisorDrawerComponent } from './shared/supervisor/supervisor-drawer.component'
import { SupervisorDrawerService } from './shared/supervisor/supervisor-drawer.service'

/**
 * Top bar + routed page, in the style of the AgentOS shell of Coday (brand left, plain links with an underlined
 * active one). Also shows which integrations the service is missing a configuration for, and the theme picker
 * (skin + light / dark / system), shared with Coday through localStorage.
 */
@Component({
  selector: 'dc-root',
  imports: [RouterOutlet, RouterLink, RouterLinkActive, ThemePickerComponent, SupervisorDrawerComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <header class="topbar">
      <a class="brand" [routerLink]="operator() ? '/watches' : '/activity'" title="Home">
        <img src="favicon.svg" alt="" width="26" height="26" />
        <span class="brand-text">coday-durable</span>
      </a>
      <nav class="links" aria-label="coday-durable navigation">
        @if (operator()) {
          <a routerLink="/watches" routerLinkActive="active" ariaCurrentWhenActive="page">Watches</a>
        }
        <a routerLink="/activity" routerLinkActive="active" ariaCurrentWhenActive="page">Activity</a>
        @if (operator()) {
          <a routerLink="/connections" routerLinkActive="active" ariaCurrentWhenActive="page">Connections</a>
          <a routerLink="/admin" routerLinkActive="active" ariaCurrentWhenActive="page">Admin</a>
        }
      </nav>
      <div class="right">
        @if (viewer()) {
          <span class="muted" title="Read-only access: the activity figures only">Read-only</span>
        }
        @if (!operator()) {
        } @else if (manifest(); as m) {
          <a
            class="config"
            routerLink="/admin"
            title="Open the Admin settings"
            aria-label="Configuration status: open the Admin settings"
          >
            @for (item of configItems(m); track item.label) {
              <span [class]="status(item.ok ? 'ok' : 'warn')" [title]="item.ok ? 'Configured' : 'Not configured'">
                {{ item.label }}
              </span>
            }
          </a>
        } @else if (down()) {
          <a class="config" routerLink="/admin" title="Open the Admin settings">
            <span [class]="status('bad')">Service unreachable</span>
          </a>
        }
        @if (operator()) {
          <button
            class="btn btn-secondary btn-sm agent-toggle"
            [class.on]="drawer.open()"
            [attr.aria-pressed]="drawer.open()"
            (click)="drawer.toggle()"
            title="Supervisor agent: sequencing of the Factory runs"
          >
            <span class="material-icons ico lg" aria-hidden="true">smart_toy</span>
            Agent
            @if (drawer.openQuestions() > 0) {
              <span class="badge" [attr.aria-label]="drawer.openQuestions() + ' open questions'">{{
                drawer.openQuestions()
              }}</span>
            }
          </button>
        }
        <ds-theme-picker />
      </div>
    </header>
    <div class="layout" [class.with-drawer]="operator() && drawer.open()" [style.--drawer-width.px]="drawer.width()">
      <main class="page">
        <router-outlet />
      </main>
      @if (operator() && drawer.open()) {
        <dc-supervisor-drawer />
      }
    </div>
  `,
  styles: `
    .topbar {
      position: sticky;
      top: 0;
      z-index: 5;
      display: flex;
      align-items: center;
      gap: 8px 28px;
      flex-wrap: wrap;
      padding: 14px 24px;
      border-bottom: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
      background: var(--color-bg, #f2f2f3);
    }
    .brand {
      display: flex;
      align-items: center;
      gap: 8px;
      color: var(--color-text, #1d1f20);
      text-decoration: none;
      transition: opacity 140ms ease;
    }
    .brand:hover {
      color: var(--color-text, #1d1f20);
      opacity: 0.8;
    }
    .brand-text {
      color: var(--color-text, #1d1f20);
      font-size: 18px;
      font-weight: 700;
      letter-spacing: -0.02em;
      white-space: nowrap;
    }
    .links {
      display: flex;
      align-items: center;
      gap: 22px;
    }
    .links a {
      color: var(--color-text, #1d1f20);
      font-family: var(--font-body, sans-serif);
      font-size: 14px;
      text-decoration: none;
      text-underline-offset: 4px;
    }
    .links a:hover,
    .links a.active {
      color: var(--color-accent-700, #416180);
    }
    .links a.active {
      text-decoration: underline;
    }
    .right {
      display: flex;
      align-items: center;
      gap: 8px 16px;
      margin-left: auto;
      flex-wrap: wrap;
    }
    .config {
      display: flex;
      gap: 6px;
      flex-wrap: wrap;
      text-decoration: none;
    }
    .page {
      width: min(1180px, 100%);
      margin: 0 auto;
      padding: 24px;
    }
    /* Split view: the page keeps its width beside the drawer, it is not covered by it. */
    .layout {
      display: block;
    }
    .layout.with-drawer {
      display: grid;
      grid-template-columns: minmax(0, 1fr) var(--drawer-width, 420px);
      align-items: start;
    }
    .layout .page {
      min-width: 0;
    }
    .layout dc-supervisor-drawer {
      min-width: 0;
      position: sticky;
      top: 61px;
      height: calc(100vh - 61px);
    }
    .agent-toggle {
      position: relative;
    }
    .agent-toggle.on {
      border-color: var(--color-accent, #5980a6);
      background: var(--color-accent-100, #eef6ff);
    }
    .badge {
      min-width: 18px;
      padding: 0 5px;
      border-radius: 9px;
      background: var(--color-accent-700, #6d3fc4);
      color: var(--color-bg, #fff);
      font-size: 11px;
      font-weight: 700;
      line-height: 18px;
      text-align: center;
    }
    @media (max-width: 960px) {
      .layout.with-drawer {
        display: block;
      }
      .layout dc-supervisor-drawer {
        position: static;
        height: auto;
      }
    }
    /*
     * Desktop: the shell is exactly as tall as the window and the page never scrolls as a whole. The topbar keeps its
     * natural height, the layout takes the rest, and the page (left) and the drawer (right) each scroll on their own. A
     * page that wants to fit the window (watch detail) makes its host a shrinkable flex item of .page; every other page
     * keeps its natural height and simply scrolls inside .page. Below this width the page scrolls as a whole, as before.
     */
    @media (min-width: 961px) {
      :host {
        display: flex;
        flex-direction: column;
        height: 100vh;
        height: 100dvh;
      }
      .topbar {
        position: static;
        flex: none;
      }
      .layout {
        display: grid;
        grid-template-columns: minmax(0, 1fr);
        grid-template-rows: minmax(0, 1fr);
        align-items: stretch;
        flex: 1 1 auto;
        min-height: 0;
        overflow: hidden;
      }
      .layout.with-drawer {
        grid-template-columns: minmax(0, 1fr) var(--drawer-width, 420px);
        align-items: stretch;
      }
      /* The scroll container spans the whole column (scrollbar at its edge); the 1180px cap is made with the padding. */
      .layout .page {
        display: flex;
        flex-direction: column;
        width: auto;
        min-height: 0;
        margin: 0;
        padding-inline: max(24px, calc((100% - 1180px) / 2 + 24px));
        overflow-y: auto;
      }
      .layout dc-supervisor-drawer {
        position: static;
        height: 100%;
      }
    }
    @media (max-width: 760px) {
      .topbar {
        padding: 10px 16px;
      }
      .right {
        margin-left: 0;
        width: 100%;
      }
      .page {
        padding: 16px;
      }
    }
  `,
})
export class ShellComponent implements OnDestroy {
  private readonly api = inject(DurableApiService)
  private readonly destroyRef = inject(DestroyRef)
  protected readonly drawer = inject(SupervisorDrawerService)
  protected readonly manifest = signal<ModuleManifest | null>(null)
  protected readonly down = signal(false)
  protected readonly status = statusClass
  private readonly roles = inject(RoleService)
  /** Until the role is known, nothing of the operators is shown nor started (a viewer would only get 403s). */
  protected readonly operator = computed(() => this.roles.role() === 'OPERATOR')
  protected readonly viewer = computed(() => this.roles.role() === 'VIEWER')
  private started = false

  constructor() {
    this.roles.role$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe((role) => {
      if (role !== 'OPERATOR' || this.started) return
      this.started = true
      this.loadManifest()
      // The pills tell what the service is configured with: saving the Admin settings can change it.
      this.api.settingsSaved$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe(() => this.loadManifest())
      // The badge of open questions lives in the topbar, drawer open or not.
      this.drawer.start()
    })
  }

  private loadManifest(): void {
    this.api.module().subscribe({
      next: (m) => {
        this.manifest.set(m)
        this.down.set(false)
      },
      error: () => this.down.set(true),
    })
  }

  ngOnDestroy(): void {
    if (this.started) this.drawer.stop()
  }

  protected configItems(m: ModuleManifest): { label: string; ok: boolean }[] {
    return [
      { label: m.configured.datadogMode === 'agentos' ? 'Datadog via AgentOS' : 'Datadog', ok: m.configured.datadog },
      { label: 'Judge', ok: m.configured.judge },
      { label: 'Slack', ok: m.configured.slack },
      { label: 'Agent', ok: m.configured.agentConfig },
    ]
  }
}
