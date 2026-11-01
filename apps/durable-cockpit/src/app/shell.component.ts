import { ChangeDetectionStrategy, Component, inject, signal } from '@angular/core'
import { RouterLink, RouterOutlet } from '@angular/router'
import { DurableApiService } from './core/durable-api.service'
import { ModuleManifest } from './core/models'

/** Top bar + routed page. Shows which integrations the service is missing a configuration for. */
@Component({
  selector: 'dc-root',
  imports: [RouterOutlet, RouterLink],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <header class="topbar">
      <a class="brand" routerLink="/watches">
        <img src="favicon.svg" alt="" width="22" height="22" />
        <span>coday-durable</span>
      </a>
      @if (manifest(); as m) {
        <div class="config">
          @for (item of configItems(m); track item.label) {
            <span class="pill" [class.ok]="item.ok" [title]="item.ok ? 'Configured' : 'Not configured'">
              {{ item.label }}
            </span>
          }
        </div>
      } @else if (down()) {
        <span class="pill bad">Service unreachable</span>
      }
    </header>
    <main class="page">
      <router-outlet />
    </main>
  `,
  styles: `
    .topbar {
      display: flex;
      align-items: center;
      gap: 16px;
      flex-wrap: wrap;
      padding: 10px 24px;
      background: var(--surface);
      border-bottom: 1px solid var(--border);
      position: sticky;
      top: 0;
      z-index: 5;
    }
    .brand {
      display: flex;
      align-items: center;
      gap: 8px;
      font-weight: 700;
      color: var(--text);
      text-decoration: none;
    }
    .config {
      display: flex;
      gap: 6px;
      margin-left: auto;
      flex-wrap: wrap;
    }
    .page {
      max-width: 1200px;
      margin: 0 auto;
      padding: 24px;
    }
    @media (max-width: 640px) {
      .topbar,
      .page {
        padding-left: 16px;
        padding-right: 16px;
      }
    }
  `,
})
export class ShellComponent {
  private readonly api = inject(DurableApiService)
  protected readonly manifest = signal<ModuleManifest | null>(null)
  protected readonly down = signal(false)

  constructor() {
    this.api.module().subscribe({ next: (m) => this.manifest.set(m), error: () => this.down.set(true) })
  }

  protected configItems(m: ModuleManifest): { label: string; ok: boolean }[] {
    return [
      { label: 'Datadog', ok: m.configured.datadog },
      { label: 'Judge', ok: m.configured.judge },
      { label: 'Slack', ok: m.configured.slack },
      { label: 'Agent', ok: m.configured.agentConfig },
    ]
  }
}
