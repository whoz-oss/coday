import { Directive } from '@angular/core'

/**
 * dsSurface — the bordered surface of a block of a page, on a native element (`section`, `article`, `form`, `div`):
 * page background, divider border, the medium radius of the skin. No padding, no heading, no shadow, no hover: the
 * element keeps its own layout (padding, overflow, grid) and its own heading level. `ds-card` is the same surface with a
 * padding and an optional `h3`; prefer it when the block is plain content.
 *
 * A class kept on a dsSurface element is a layout rule only (padding, gap, display, overflow, grid, min-width, margin),
 * never a look (background, border, radius, shadow).
 *
 * @example
 * <section dsSurface class="phase" aria-labelledby="phase-title">…</section>
 */
@Directive({
  selector: '[dsSurface]',
  host: { class: 'ds-surface' },
})
export class SurfaceDirective {}
