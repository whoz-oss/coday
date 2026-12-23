import { Injectable, OnDestroy, signal } from '@angular/core'

const CLOCK_TICK_MS = 60_000

/**
 * Shared wall clock refreshed once a minute. Relative ages read `now()`, so the templates that show them re-render
 * every minute without any HTTP call.
 */
@Injectable({ providedIn: 'root' })
export class ClockService implements OnDestroy {
  readonly now = signal(Date.now())
  private readonly timer = setInterval(() => this.now.set(Date.now()), CLOCK_TICK_MS)

  ngOnDestroy(): void {
    clearInterval(this.timer)
  }
}
