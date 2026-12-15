import { computed, inject, Injectable, Signal } from '@angular/core'
import { toObservable, toSignal } from '@angular/core/rxjs-interop'
import {
  EffectiveSettings,
  NamespaceEffectiveSettingsControllerService,
  ReasoningEffort,
} from '@whoz-oss/agentos-api-client'
import { catchError, debounceTime, distinctUntilChanged, map, Observable, of, switchMap } from 'rxjs'

/** What the composer asks the server: who answers next, and the model and effort the case has chosen, if any. */
export interface EffectiveSettingsQuery {
  namespaceId: string
  /** The agent addressed (typed after `@` or last selected); null or absent for the namespace default agent. */
  agentName?: string | null
  /** The model chosen on the case; null or absent when the case has none. */
  modelName?: string | null
  /** The effort chosen on the case; null or absent when the case has none. */
  reasoningEffort?: ReasoningEffort | null
}

/** How long a query must rest before it is sent: typing an `@mention` changes it on every key. */
export const EFFECTIVE_SETTINGS_DEBOUNCE_MS = 150

function sameQuery(a: EffectiveSettingsQuery | null, b: EffectiveSettingsQuery | null): boolean {
  if (a === null || b === null) return a === b
  return (
    a.namespaceId === b.namespaceId &&
    (a.agentName || null) === (b.agentName || null) &&
    (a.modelName || null) === (b.modelName || null) &&
    (a.reasoningEffort || null) === (b.reasoningEffort || null)
  )
}

/**
 * The model and the reasoning effort the next message of a case will really run with, as the server resolves them
 * (the code the agent launch uses), so that the composer can show them instead of "agent default".
 */
@Injectable({ providedIn: 'root' })
export class EffectiveSettingsStateService {
  private readonly api = inject(NamespaceEffectiveSettingsControllerService)

  /** The settings the server resolves, or null when no model resolves or the answer cannot be read. */
  resolve(query: EffectiveSettingsQuery): Observable<EffectiveSettings | null> {
    return this.api
      .getNamespaceEffectiveSettings(
        query.namespaceId,
        query.agentName || undefined,
        query.modelName || undefined,
        query.reasoningEffort || undefined
      )
      .pipe(
        map((settings) => (settings.apiModelName ? settings : null)),
        catchError(() => of(null))
      )
  }

  /**
   * Follows [query] (null = nothing to show): the same query does not call again, a query rests for a moment before
   * it is sent, and a late answer never lands.
   *
   * An answer is only ever shown for the query it was resolved for: the signal returned reads null the moment [query]
   * differs from that one, without waiting for the asynchronous pipeline (toObservable emits in an effect), so that
   * the host never pairs the previous answer with a new choice. Meanwhile the chip shows the choices of the case.
   * Call it in an injection context.
   */
  follow(query: Signal<EffectiveSettingsQuery | null>): Signal<EffectiveSettings | null> {
    const answer = toSignal(
      toObservable(query).pipe(
        distinctUntilChanged(sameQuery),
        debounceTime(EFFECTIVE_SETTINGS_DEBOUNCE_MS),
        switchMap((current) =>
          current ? this.resolve(current).pipe(map((settings) => ({ query: current, settings }))) : of(null)
        )
      ),
      { initialValue: null }
    )
    return computed(() => {
      const current = query()
      const last = answer()
      return current && last && sameQuery(last.query, current) ? last.settings : null
    })
  }
}
