import { Component, ChangeDetectionStrategy, inject } from '@angular/core'
import { toSignal } from '@angular/core/rxjs-interop'
import {
  NavigationCancel,
  NavigationEnd,
  NavigationError,
  NavigationSkipped,
  NavigationStart,
  Router,
  RouterModule,
} from '@angular/router'
import { filter, map } from 'rxjs'

type Event_ = NavigationStart | NavigationEnd | NavigationCancel | NavigationError | NavigationSkipped

/** What the router is doing, as far as the user can tell. */
export type NavigationPhase = 'pending' | 'idle' | 'failed' | 'outdated'

const CHUNK_LOAD_MESSAGE =
  /Failed to fetch dynamically imported module|error loading dynamically imported module|Importing a module script failed|Loading chunk [\w-]+ failed/i

/**
 * Whether an error is a lazy chunk that cannot be loaded: after a deployment the hashed file of the old build no longer
 * exists. Chromium, Firefox and Safari word it differently, webpack-style loaders name the error.
 */
export function isChunkLoadError(error: unknown): boolean {
  if (!(error instanceof Error)) return false
  return error.name === 'ChunkLoadError' || CHUNK_LOAD_MESSAGE.test(error.message)
}

const toPhase = (event: Event_): NavigationPhase =>
  event instanceof NavigationStart
    ? 'pending'
    : event instanceof NavigationError
      ? isChunkLoadError(event.error)
        ? 'outdated'
        : 'failed'
      : 'idle'

@Component({
  imports: [RouterModule],
  selector: 'app-root',
  templateUrl: './app.html',
  changeDetection: ChangeDetectionStrategy.Eager,
  styleUrl: './app.scss',
})
export class App {
  protected title = 'client'

  /**
   * `pending` while a navigation is in flight (route guards, lazy chunks) and before the first one starts,
   * `failed` when it errored, `outdated` when it errored on a lazy chunk that no longer exists (a newer Coday was
   * deployed: the page must be reloaded, by the user).
   * The router renders nothing for a first navigation that waits on a guard (e.g. AgentOS still booting) or
   * that failed, so without this the user would stare at a blank page.
   */
  protected readonly phase = toSignal(
    inject(Router).events.pipe(
      filter(
        (e): e is Event_ =>
          e instanceof NavigationStart ||
          e instanceof NavigationEnd ||
          e instanceof NavigationCancel ||
          e instanceof NavigationError ||
          e instanceof NavigationSkipped
      ),
      map(toPhase)
    ),
    { initialValue: 'pending' as NavigationPhase }
  )

  protected reload(): void {
    window.location.reload()
  }
}
