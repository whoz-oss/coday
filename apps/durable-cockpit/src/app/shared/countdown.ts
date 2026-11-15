import { ChangeDetectionStrategy, Component, DestroyRef, computed, inject, input, signal } from '@angular/core'

/** `m:ss` left before [ms] elapse (`h:mm:ss` from one hour); 'due now' once it is reached. */
export function formatRemaining(ms: number): string {
  if (ms <= 0) return 'due now'
  const total = Math.ceil(ms / 1000)
  const h = Math.floor(total / 3600)
  const m = Math.floor((total % 3600) / 60)
  const s = total % 60
  const ss = String(s).padStart(2, '0')
  return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${ss}` : `${m}:${ss}`
}

/**
 * Time left until [at] (an ISO instant), refreshed every second. Past [at] it says 'due now': AgentOS ticks every 30 s
 * and the run itself takes a while, the next `nextSweepAt` arrives with the next poll of the summary.
 */
@Component({
  selector: 'dc-countdown',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `{{ text() }}`,
})
export class CountdownComponent {
  readonly at = input<string | undefined>()

  private readonly now = signal(Date.now())
  protected readonly text = computed(() => {
    const at = this.at()
    const target = at ? Date.parse(at) : NaN
    return Number.isNaN(target) ? '' : formatRemaining(target - this.now())
  })

  constructor() {
    const timer = setInterval(() => this.now.set(Date.now()), 1000)
    inject(DestroyRef).onDestroy(() => clearInterval(timer))
  }
}
