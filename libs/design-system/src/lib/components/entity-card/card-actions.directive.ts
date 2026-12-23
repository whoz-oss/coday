import { Directive } from '@angular/core'

/**
 * Marker directive for the card actions slot in `ds-entity-card`.
 *
 * Usage:
 * ```html
 * <ds-entity-card ...>
 *   <ng-container dsCardActions>
 *     <button dsIconButton label="Edit" (click)="edit()">...</button>
 *   </ng-container>
 * </ds-entity-card>
 * ```
 */
@Directive({ selector: '[dsCardActions]', standalone: true })
export class CardActionsDirective {}
