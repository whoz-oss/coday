import { Injectable, OnDestroy, signal } from '@angular/core'

@Injectable({ providedIn: 'root' })
export class ClockService implements OnDestroy {
  readonly now = signal(Date.now())
  private readonly timer = setInterval(() => this.now.set(Date.now()), 60_000)
  ngOnDestroy(): void { clearInterval(this.timer) }
}
