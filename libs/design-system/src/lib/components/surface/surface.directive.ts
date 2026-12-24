import { booleanAttribute, Directive, input } from '@angular/core'

export type DsSurfaceVariant = 'default' | 'muted' | 'interactive'

/**
 * dsSurface — the bordered surface of a block of a page, on a native element (`section`, `article`, `form`, `div`):
 * page background, divider border, the medium radius of the skin. No padding, no heading, no shadow: the element keeps
 * its own layout (padding, overflow, grid) and its own heading level. `ds-card` is the same surface with a padding and
 * an optional `h3`; prefer it when the block is plain content.
 *
 * `dsSurface="muted"` = an inner block inside a page block (form, submitted work, list item, code block):
 * `--color-surface-muted`. `dsSurface="interactive"` = the whole block is an `a` or a `button`: hover and focus ring of
 * the primitive; the host keeps only layout (and `padding: 0` on a button). `dsSurfaceEdge` = 3px leading edge, its
 * colour is the custom property `--ds-surface-edge-color` set by the host (a property, not a look).
 *
 * A class kept on a dsSurface element is a layout rule only (padding, gap, display, overflow, grid, min-width, margin),
 * never a look (background, border, radius, shadow). The directive adds no role, no tabindex and no focus handling.
 *
 * @example
 * <section dsSurface class="phase" aria-labelledby="phase-title">…</section>
 */
@Directive({
  selector: '[dsSurface]',
  host: {
    class: 'ds-surface',
    '[class.ds-surface--muted]': "variant() === 'muted'",
    '[class.ds-surface--interactive]': "variant() === 'interactive'",
    '[class.ds-surface--edge]': 'edge()',
  },
})
export class SurfaceDirective {
  /** `muted`: an inner block on a page block (muted background); `interactive`: the whole block is a link or a button. */
  readonly variant = input<DsSurfaceVariant, DsSurfaceVariant | ''>('default', {
    alias: 'dsSurface',
    transform: (value) => value || 'default',
  })

  /** A 3px leading edge in `--ds-surface-edge-color` (a status tone set by the host), like ds-notice. */
  readonly edge = input(false, { alias: 'dsSurfaceEdge', transform: booleanAttribute })
}
