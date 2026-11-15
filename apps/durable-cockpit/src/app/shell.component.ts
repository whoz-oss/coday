import { ChangeDetectionStrategy, Component, inject, signal } from '@angular/core'
import { RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router'
import { ThemePickerComponent } from '@whoz-oss/design-system'
import { DurableApiService } from './core/durable-api.service'
import { ModuleManifest } from './core/models'
import { statusClass } from './shared/pills'

/**
 * Top bar + routed page, in the style of the AgentOS shell of Coday (brand left, plain links with an underlined
 * active one). Also shows which integrations the service is missing a configuration for, and the theme picker
 * (skin + light / dark / system), shared with Coday through localStorage.
 */
@Component({
  selector: 'dc-root',
  imports: [RouterOutlet, RouterLink, RouterLinkActive, ThemePickerComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <header class="topbar">
      <a class="brand" routerLink="/watches" title="Watches">
        <img src="favicon.svg" alt="" width="26" height="26" />
        <span class="brand-text">coday-durable</span>
      </a>
      <nav class="links" aria-label="coday-durable navigation">
        <a routerLink="/watches" routerLinkActive="active" ariaCurrentWhenActive="page">Watches</a>
        <a routerLink="/connections" routerLinkActive="active" ariaCurrentWhenActive="page">Connections</a>
      </nav>
      <div class="right">
        @if (manifest(); as m) {
          <div class="config">
            @for (item of configItems(m); track item.label) {
              <span [class]="status(item.ok ? 'ok' : 'warn')" [title]="item.ok ? 'Configured' : 'Not configured'">
                {{ item.label }}
              </span>
            }
          </div>
        } @else if (down()) {
          <div class="config">
            <span [class]="status('bad')">Service unreachable</span>
          </div>
        }
        <ds-theme-picker />
      </div>
    </header>
    <main class="page">
      <router-outlet />
    </main>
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
    }
    .page {
      width: min(1180px, 100%);
      margin: 0 auto;
      padding: 24px;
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
export class ShellComponent {
  private readonly api = inject(DurableApiService)
  protected readonly manifest = signal<ModuleManifest | null>(null)
  protected readonly down = signal(false)
  protected readonly status = statusClass

  constructor() {
    this.api.module().subscribe({ next: (m) => this.manifest.set(m), error: () => this.down.set(true) })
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
