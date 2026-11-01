import { DestroyRef } from '@angular/core'

/** Calls [load] now and every [ms] while the page is visible, until [destroyRef] is destroyed. */
export function poll(destroyRef: DestroyRef, load: () => void, ms = 30_000): void {
  load()
  const timer = setInterval(() => {
    if (document.visibilityState === 'visible') load()
  }, ms)
  destroyRef.onDestroy(() => clearInterval(timer))
}
