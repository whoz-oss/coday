import { Directive, inject, TemplateRef } from '@angular/core'

/**
 * dsOptionContent — the text of each row of a `ds-option-list`, for a host that shows more than a label and a description.
 *
 * Context: `$implicit` = the OptionListItem, `index` = its option index. The template replaces the label / description
 * block; with `layout="columns"` it renders the two cells itself: `<span class="ds-option-list__label">` and
 * `<span class="ds-option-list__description">`. Inside a cell: `.ds-option-list__muted` (a dimmed part, e.g. a parameter
 * hint or a path), `.ds-option-list__icon` (a leading 18 px glyph, `aria-hidden`), any ds-* primitive.
 *
 * @example
 * <ds-option-list layout="columns" [options]="items()" label="Slash commands" (optionSelected)="pick($event)">
 *   <ng-template dsOptionContent let-option>
 *     <span class="ds-option-list__label">{{ option.label }} <span class="ds-option-list__muted">{{ hint }}</span></span>
 *     <span class="ds-option-list__description">{{ option.description }}</span>
 *   </ng-template>
 * </ds-option-list>
 */
@Directive({ selector: 'ng-template[dsOptionContent]' })
export class OptionContentDirective {
  readonly template = inject(TemplateRef)
}
