import { ChangeDetectionStrategy, Component, DestroyRef, inject, signal } from '@angular/core'
import { DecimalPipe } from '@angular/common'
import { RouterLink } from '@angular/router'
import {
  BlueprintDirective,
  EmptyStateComponent,
  SectionHeaderComponent,
  SpinnerComponent,
} from '@whoz-oss/design-system'
import { Observable } from 'rxjs'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import { watchKind, watchOriginTitle } from '../../core/items'
import { MODE_LABELS, relativeTime } from '../../core/labels'
import { WatchSummary } from '../../core/models'
import { CountdownComponent } from '../../shared/countdown'
import { SourceKindComponent, SweepStatusComponent, statusClass } from '../../shared/pills'
import { poll } from '../../shared/polling'

/** Every watch with its state and the start / stop / sweep-now buttons. */
@Component({
  selector: 'dc-watch-list',
  imports: [
    RouterLink,
    DecimalPipe,
    SweepStatusComponent,
    SourceKindComponent,
    CountdownComponent,
    SectionHeaderComponent,
    EmptyStateComponent,
    SpinnerComponent,
    BlueprintDirective,
  ],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <ds-section-header
      class="section"
      title="Watches"
      description="What coday-durable watches: each source is checked on a regular interval, critical findings trigger the watch's actions."
    >
      <a class="btn btn-primary" routerLink="/watches/new">New watch</a>
    </ds-section-header>

    @if (error()) {
      <div class="alert" role="alert">{{ error() }}</div>
    }

    @if (watches(); as list) {
      @if (list.length === 0) {
        <div class="card">
          <ds-empty-state
            icon="visibility"
            title="No watch yet"
            hint="Paste a Datadog dashboard, a Jira filter or a JQL: each source it holds is swept on a regular interval."
          >
            <a class="btn btn-primary" routerLink="/watches/new">New watch</a>
          </ds-empty-state>
        </div>
      }
      <div class="grid">
        @for (s of list; track s.watch.id) {
          <article class="card-blueprint stack watch" dsBlueprint>
            <div class="row">
              <a class="name" [routerLink]="['/watches', s.watch.id]">{{ s.watch.name }}</a>
              <span [class]="tag(s.watch.status === 'ACTIVE' ? 'ok' : '')">
                {{ s.watch.status === 'ACTIVE' ? 'Active' : 'Paused' }}
              </span>
            </div>
            <div class="row">
              <dc-source-kind [kind]="kindOf(s)" />
              <span class="muted">
                {{ originTitle(s) }} · {{ enabledSources(s) }} source(s) · every {{ s.watch.schedule.everyMinutes }} min
              </span>
            </div>
            <div class="muted">{{ modeLabel(s) }}</div>
            <div class="stats">
              <div class="stat">
                <b>{{ s.openIncidents }}</b>
                <span>open</span>
              </div>
              <div class="stat">
                <b [class.crit]="s.criticalOpen > 0">{{ s.criticalOpen }}</b>
                <span>critical</span>
              </div>
              <div class="stat">
                <b>{{ s.costTodayUsd | number: '1.2-2' }} $</b>
                <span>judge today</span>
              </div>
            </div>
            <div class="row muted">
              Last check:
              @if (s.lastSweep; as last) {
                <dc-sweep-status [status]="last.sweep.status" />
                {{ ago(last.sweep.createdAt) }}
              } @else {
                never
              }
              @if (s.watch.status === 'ACTIVE') {
                @if (s.scheduleEnabled === false) {
                  · <span [class]="tag('warn')">schedule disabled in AgentOS</span>
                } @else if (s.nextSweepAt) {
                  · next in <dc-countdown [at]="s.nextSweepAt" />
                }
              }
            </div>
            <div class="row">
              @if (s.watch.status === 'ACTIVE') {
                <button
                  class="btn btn-secondary"
                  (click)="act(s, api.stop(s.watch.id))"
                  [disabled]="busy() === s.watch.id"
                >
                  <span class="material-icons ico lg" aria-hidden="true">stop</span>
                  Stop
                </button>
              } @else {
                <button
                  class="btn btn-primary"
                  (click)="act(s, api.start(s.watch.id))"
                  [disabled]="busy() === s.watch.id"
                >
                  <span class="material-icons ico lg" aria-hidden="true">play_arrow</span>
                  Start
                </button>
              }
              <button
                class="btn btn-secondary"
                (click)="act(s, api.sweepNow(s.watch.id))"
                [disabled]="busy() === s.watch.id"
              >
                {{ busy() === s.watch.id ? 'Working…' : 'Check now' }}
              </button>
              <a class="btn btn-secondary" [routerLink]="['/watches', s.watch.id]">Details</a>
            </div>
          </article>
        }
      </div>
    } @else if (!error()) {
      <div class="empty"><ds-spinner size="lg" label="Loading watches" /></div>
    }
  `,
  styles: `
    .watch {
      align-content: start;
      gap: 12px;
    }
    .watch .name {
      margin-right: auto;
      color: var(--color-text, #1d1f20);
      font-family: var(--font-heading, monospace);
      font-size: 16px;
      font-weight: 600;
      text-decoration: none;
      overflow-wrap: anywhere;
    }
    .watch .name:hover {
      text-decoration: underline;
    }
  `,
})
export class WatchListComponent {
  protected readonly api = inject(DurableApiService)
  protected readonly tag = statusClass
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

  protected kindOf(s: WatchSummary): string {
    return watchKind(s.watch)
  }

  protected originTitle(s: WatchSummary): string {
    return watchOriginTitle(s.watch)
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
