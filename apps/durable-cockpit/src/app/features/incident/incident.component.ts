import { ChangeDetectionStrategy, Component, OnInit, computed, inject, input, signal } from '@angular/core'
import { DecimalPipe } from '@angular/common'
import { RouterLink } from '@angular/router'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import { STATUS_LABELS } from '../../core/labels'
import { Incident } from '../../core/models'
import { CategoryComponent, IncidentStatusComponent } from '../../shared/pills'

/** "https://github.com/org/repo/pull/42" → 42. */
export function pullRequestNumber(url: string): number | undefined {
  const match = /\/pull\/(\d+)/.exec(url)
  return match ? Number(match[1]) : undefined
}

/** One incident: its evidence (samples, judge verdicts), its history and the links Jira / factory / PR. */
@Component({
  selector: 'dc-incident',
  imports: [RouterLink, DecimalPipe, IncidentStatusComponent, CategoryComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    @if (incident(); as i) {
      <div class="head">
        <div>
          <a [routerLink]="['/watches', i.watchId]" class="muted">← Surveillance</a>
          <div class="row">
            <h1>{{ i.errorType || 'Incident' }}{{ i.service ? ' · ' + i.service : '' }}</h1>
            <dc-incident-status [status]="i.status" />
            <dc-category [category]="i.category" [critical]="i.critical" />
          </div>
        </div>
        <div class="actions">
          @if (isOpen()) {
            <button class="btn" (click)="act('resolve')" [disabled]="busy()">Marquer résolu</button>
            <button class="btn" (click)="act('mute')" [disabled]="busy()">Mettre en sourdine</button>
          } @else {
            <button class="btn" (click)="act('reopen')" [disabled]="busy()">Rouvrir</button>
          }
        </div>
      </div>

      @if (error()) {
        <div class="alert">{{ error() }}</div>
      }

      <div class="grid">
        <section class="card">
          <h2>Résumé</h2>
          <dl>
            <dt>Motif</dt>
            <dd>
              <code>{{ i.pattern }}</code>
            </dd>
            <dt>Occurrences</dt>
            <dd>{{ i.occurrences }} (dernier créneau : {{ i.lastWindowOccurrences }})</dd>
            <dt>Criticité</dt>
            <dd>
              {{ (i.criticality ?? null) !== null ? (i.criticality | number: '1.2-2') : '—' }} · impact
              {{ i.impact | number: '1.1-1' }}
            </dd>
            <dt>Première vue</dt>
            <dd>{{ time(i.firstSeen) }}</dd>
            <dt>Dernière vue</dt>
            <dd>{{ time(i.lastSeen) }}</dd>
            @if (i.reopenCount) {
              <dt>Réouvertures</dt>
              <dd>{{ i.reopenCount }}</dd>
            }
            <dt>Empreinte</dt>
            <dd>
              <code class="muted">{{ i.fingerprint }}</code>
            </dd>
          </dl>
        </section>

        <section class="card">
          <h2>Suivi</h2>
          <dl>
            <dt>Datadog</dt>
            <dd>
              @if (i.datadogUrl) {
                <a [href]="i.datadogUrl" target="_blank" rel="noopener">Log Explorer ↗</a>
              } @else {
                —
              }
            </dd>
            <dt>Ticket Jira</dt>
            <dd>
              @if (i.jiraKey) {
                <span class="pill info">{{ i.jiraKey }}</span>
              } @else {
                <span class="muted">{{ i.critical ? 'en attente de l’agent' : 'non critique' }}</span>
              }
            </dd>
            <dt>Workflow factory</dt>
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
                <a [href]="i.pullRequestUrl" target="_blank" rel="noopener"> PR #{{ i.pullRequestNumber ?? '' }} ↗ </a>
              } @else {
                <form class="row" (submit)="declarePr($event, prUrl.value)">
                  <input #prUrl placeholder="https://github.com/…/pull/42" style="flex: 1; min-width: 180px" />
                  <button class="btn small" type="submit" [disabled]="busy()">Déclarer</button>
                </form>
              }
            </dd>
          </dl>
        </section>
      </div>

      <section class="card" style="margin-top: 16px">
        <h2>Verdicts du juge</h2>
        @if (i.verdicts.length) {
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Commande</th>
                  <th>Verdict</th>
                  <th>Score</th>
                  <th>Raison</th>
                  <th>Date</th>
                </tr>
              </thead>
              <tbody>
                @for (v of i.verdicts; track $index) {
                  <tr>
                    <td>
                      <code>{{ v.command }}&#64;{{ v.version }}</code>
                    </td>
                    <td>
                      <b>{{ v.value }}</b>
                    </td>
                    <td>{{ (v.score ?? null) !== null ? (v.score | number: '1.2-2') : '—' }}</td>
                    <td>{{ v.reason || '—' }}</td>
                    <td class="muted">{{ time(v.at) }}</td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
        } @else {
          <div class="muted">Aucun appel au juge (incident écarté ou classé par les règles).</div>
        }
      </section>

      <section class="card" style="margin-top: 16px">
        <h2>Échantillons de logs</h2>
        @for (l of i.samples; track $index) {
          <div class="sample">
            <div class="muted mono">
              {{ time(l.timestamp) }} · {{ l.service || '—' }} · {{ l.status || '?' }}
              @if (l.host) {
                · {{ l.host }}
              }
            </div>
            <pre>{{ l.message }}</pre>
          </div>
        } @empty {
          <div class="muted">Aucun échantillon.</div>
        }
      </section>

      <section class="card" style="margin-top: 16px">
        <h2>Historique</h2>
        <ol class="history">
          @for (h of history(); track $index) {
            <li>
              <span class="muted">{{ time(h.at) }}</span>
              <b>{{ statusLabels[h.status] }}</b>
              @if (h.note) {
                <span class="muted">— {{ h.note }}</span>
              }
            </li>
          }
        </ol>
      </section>
    } @else if (error()) {
      <div class="alert">{{ error() }}</div>
    } @else {
      <div class="empty">Chargement…</div>
    }
  `,
  styles: `
    dl {
      display: grid;
      grid-template-columns: max-content 1fr;
      gap: 6px 16px;
      margin: 0;
    }
    dt {
      color: var(--muted);
    }
    dd {
      margin: 0;
      overflow-wrap: anywhere;
    }
    .sample {
      padding: 8px 0;
      border-bottom: 1px solid var(--border);
    }
    .history {
      margin: 0;
      padding-left: 18px;
      display: grid;
      gap: 6px;
    }
    .history li span,
    .history li b {
      margin-right: 8px;
    }
  `,
})
export class IncidentComponent implements OnInit {
  readonly id = input.required<string>()

  private readonly api = inject(DurableApiService)
  protected readonly incident = signal<Incident | null>(null)
  protected readonly error = signal<string | null>(null)
  protected readonly busy = signal(false)
  protected readonly statusLabels = STATUS_LABELS

  protected readonly isOpen = computed(() =>
    ['DETECTED', 'TICKETED', 'FIXING', 'IN_REVIEW'].includes(this.incident()?.status ?? '')
  )
  /** Newest first. */
  protected readonly history = computed(() => [...(this.incident()?.history ?? [])].reverse())

  ngOnInit(): void {
    this.api.incident(this.id()).subscribe({
      next: (i) => this.incident.set(i),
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
      this.error.set('URL de PR invalide.')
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

  protected time(iso: string): string {
    return new Date(iso).toLocaleString('fr-FR')
  }
}
