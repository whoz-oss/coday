import { Directive } from '@angular/core'

/**
 * dsSurfaceHeader — the header row of a dsSurface panel: optional decorative leading icon, the `h2` of the panel, then
 * free content (counts, filters, tags). Divider under it. Layout classes only on the host.
 *
 * @example
 * <header dsSurfaceHeader><mat-icon aria-hidden="true">event</mat-icon><h2>Events</h2><span class="count">3</span></header>
 */
@Directive({
  selector: '[dsSurfaceHeader]',
  host: { class: 'ds-surface-header' },
})
export class SurfaceHeaderDirective {}
