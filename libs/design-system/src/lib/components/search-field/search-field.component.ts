import { ChangeDetectionStrategy, Component } from '@angular/core'
import { DS_SEARCH_FIELD } from './search-field-context'

/**
 * ds-search-field — a filter / search box: a search icon, the projected native input, an optional clear button.
 *
 * ```html
 * <ds-search-field>
 *   <input dsControl type="search" aria-label="Filter cases" [value]="q()" (input)="…" (keyup.escape)="…" />
 *   @if (q()) { <button dsIconButton size="sm" dsSearchFieldClear label="Clear filter" (click)="…">…</button> }
 * </ds-search-field>
 * ```
 *
 * The page keeps the input (value, handlers, refs, role) and its accessible name: an aria-label (the label is
 * visually hidden in a search box; the placeholder is never the name). The field draws the icon (decorative) and
 * lays out the element marked `dsSearchFieldClear` at the end, inside the box. No Escape / clear behaviour is added:
 * the page owns it.
 */
@Component({
  selector: 'ds-search-field',
  providers: [{ provide: DS_SEARCH_FIELD, useValue: true }],
  template: `
    <span class="ds-search-field__icon material-symbols-outlined" aria-hidden="true">search</span>
    <ng-content />
    <span class="ds-search-field__clear"><ng-content select="[dsSearchFieldClear]" /></span>
  `,
  styleUrl: './search-field.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class SearchFieldComponent {}
