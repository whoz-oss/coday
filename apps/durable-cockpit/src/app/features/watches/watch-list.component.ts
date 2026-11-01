import { ChangeDetectionStrategy, Component, DestroyRef, inject, signal } from '@angular/core'
import { DecimalPipe } from '@angular/common'
import { RouterLink } from '@angular/router'
import { Observable } from 'rxjs'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import { MODE_LABELS, relativeTime } from '../../core/labels'
import { WatchSummary } from '../../core/models'
import { SweepStatusComponent } from '../../shared/pills'
import { poll } from '../../shared/polling'

/** Every watch with its state and the start / stop / sweep-now buttons. */
@Component({
  selector: 'dc-watch-list',
  imports: [RouterLink, DecimalPipe, SweepStatusComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="head">
      <h1>Surveillances</h1>
      <div class="actions">
        <a class="btn primary" routerLink="/watches/new">+ Nouvelle surveillance</a>
      </div>
    </div>

    @if (error()) {
      <div class="alert">{{ error() }}</div>
    }

    @if (watches(); as list) {
      @if (list.length === 0) {
        <div class="card empty">
          Aucune surveillance. Créez-en une à partir d'un dashboard Datadog : chaque widget de logs devient une source
          analysée à intervalle régulier.
        </div>
      }
      <div class="grid">
        @for (s of list; track s.watch.id) {
          <article class="card stack watch">
            <div class="row">
              <a class="name" [routerLink]="['/watches', s.watch.id]">{{ s.watch.name }}</a>
              <span class="pill" [class.ok]="s.watch.status === 'ACTIVE'">
                {{ s.watch.status === 'ACTIVE' ? 'Active' : 'En pause' }}
              </span>
            </div>
            <div class="muted">
              {{ s.watch.dashboard.title || s.watch.dashboard.dashboardId }} · {{ enabledSources(s) }} source(s) ·
              toutes les {{ s.watch.schedule.everyMinutes }} min
              <br />
              {{ modeLabel(s) }}
            </div>
            <div class="stats">
              <div class="stat">
                <b>{{ s.openIncidents }}</b>
                <span>incidents ouverts</span>
              </div>
              <div class="stat">
                <b [class.crit]="s.criticalOpen > 0">{{ s.criticalOpen }}</b>
                <span>critiques</span>
              </div>
              <div class="stat">
                <b>{{ s.costTodayUsd | number: '1.2-2' }} $</b>
                <span>juge aujourd'hui</span>
              </div>
            </div>
            <div class="row muted">
              Dernier sweep :
              @if (s.lastSweep; as last) {
                <dc-sweep-status [status]="last.sweep.status" />
                {{ ago(last.sweep.createdAt) }}
              } @else {
                jamais
              }
            </div>
            <div class="row">
              @if (s.watch.status === 'ACTIVE') {
                <button class="btn" (click)="act(s, api.stop(s.watch.id))" [disabled]="busy() === s.watch.id">
                  ■ Stop
                </button>
              } @else {
                <button class="btn primary" (click)="act(s, api.start(s.watch.id))" [disabled]="busy() === s.watch.id">
                  ▶ Start
                </button>
              }
              <button class="btn" (click)="act(s, api.sweepNow(s.watch.id))" [disabled]="busy() === s.watch.id">
                Analyser maintenant
              </button>
              <a class="btn" [routerLink]="['/watches', s.watch.id]">Détail</a>
            </div>
          </article>
        }
      </div>
    } @else if (!error()) {
      <div class="empty">Chargement…</div>
    }
  `,
  styles: `
    .watch .name {
      font-weight: 700;
      font-size: 16px;
      color: var(--text);
      text-decoration: none;
      margin-right: auto;
    }
    .crit {
      color: var(--bad);
    }
  `,
})
export class WatchListComponent {
  protected readonly api = inject(DurableApiService)
  protected readonly watches = signal<WatchSummary[] | null>(null)
  protected readonly error = signal<string | null>(null)
  protected readonly busy = signal<string | null>(null)

  constructor() {
    poll(inject(DestroyRef), () => this.load())
  }

  protected load(): void {
    this.api.watches().subscribe({
      next: (list) => {
        this.watches.set(list)
        this.error.set(null)
      },
      error: (e) => this.error.set(errorMessage(e)),
    })
  }

  protected act(s: WatchSummary, call: Observable<unknown>): void {
    this.busy.set(s.watch.id)
    call.subscribe({
      next: () => {
        this.busy.set(null)
        this.load()
      },
      error: (e) => {
        this.busy.set(null)
        this.error.set(`${s.watch.name} : ${errorMessage(e)}`)
      },
    })
  }

  protected enabledSources(s: WatchSummary): number {
    return s.watch.sources.filter((src) => src.enabled).length
  }

  protected modeLabel(s: WatchSummary): string {
    return MODE_LABELS[s.watch.actions.mode]
  }

  protected ago(iso: string): string {
    return relativeTime(iso)
  }
}
