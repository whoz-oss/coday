import { ChangeDetectionStrategy, Component, ContentChild, EventEmitter, Input, Output } from '@angular/core'
import { MatRippleModule } from '@angular/material/core'
import { MatTooltipModule } from '@angular/material/tooltip'
import { CardActionsDirective } from './card-actions.directive'
import { DsStatusTone, StatusComponent } from '../status/status.component'

export interface EntityCardBadge {
  label: string
  tone: DsStatusTone
}

/**
 * DsEntityCard — a generic card for entity list pages.
 *
 * Displays a name, optional description, optional state badges (`ds-status`), and an optional
 * actions slot via the `dsCardActions` directive.
 *
 * When actions are projected, the card surface is not clickable — only the
 * `selected` output via the body click is suppressed; action buttons handle
 * their own events. When no actions are projected, the whole card is a
 * keyboard-accessible clickable surface.
 *
 * CSS contract: --color-text, --color-text-secondary,
 * --color-bg-secondary, --color-bg-hover, --color-border, --color-primary
 *
 * @example Basic (project-list style)
 * <ds-entity-card id="my-project" name="My Project" (selected)="onSelect($event)" />
 *
 * @example With actions (prompt-list style)
 * <ds-entity-card id="p1" name="My Prompt" description="Does X" (selected)="onOpen($event)">
 *   <ng-container dsCardActions>
 *     <button dsIconButton label="Edit" (click)="edit(p1)"><mat-icon aria-hidden="true">edit</mat-icon></button>
 *     <button dsIconButton label="Delete" (click)="delete(p1)"><mat-icon aria-hidden="true">delete</mat-icon></button>
 *   </ng-container>
 * </ds-entity-card>
 */
@Component({
  selector: 'ds-entity-card',
  standalone: true,
  imports: [MatRippleModule, MatTooltipModule, StatusComponent],
  templateUrl: './entity-card.component.html',
  styleUrl: './entity-card.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class EntityCardComponent {
  @Input({ required: true }) id!: string
  @Input({ required: true }) name!: string
  @Input() description: string | undefined = undefined
  @Input() badges: EntityCardBadge[] = []

  @Output() selected = new EventEmitter<string>()

  @ContentChild(CardActionsDirective) protected cardActions?: CardActionsDirective

  protected get hasActions(): boolean {
    return this.cardActions !== undefined
  }

  protected onClick(): void {
    this.selected.emit(this.id)
  }
}
