import {
  AfterViewInit,
  ChangeDetectionStrategy,
  Component,
  EventEmitter,
  Input,
  Output,
  ViewChild,
} from '@angular/core'
import { MatDivider } from '@angular/material/divider'
import { MatIcon } from '@angular/material/icon'
import { MatMenu, MatMenuModule } from '@angular/material/menu'
import { IconButtonDirective } from '../icon-button/icon-button.directive'

/**
 * `inline`: the small trigger (32 px) of a row action (star / delete);
 * `default`: the regular trigger (40 px). Both are a native `dsIconButton`, 44 px with a coarse pointer.
 */
export type KebabMenuAppearance = 'default' | 'inline'

export interface KebabMenuItem {
  /** Unique key identifying this action — emitted on selection. */
  key: string
  /** Display label shown in the menu. */
  label: string
  /** Optional Material icon name shown before the label. */
  icon?: string
  /** Fills the icon glyph, for an icon whose filled form is a state, such as a favourite. */
  iconFilled?: boolean
  /** Visual variant — 'danger' renders the item in error color, 'separator' renders a divider (label and key are ignored). */
  variant?: 'default' | 'danger' | 'separator'
  /** When true the item is shown but cannot be clicked. */
  disabled?: boolean
  /** Optional automation identifier rendered as `data-track` on the menu item. */
  track?: string
}

/**
 * DsKebabMenu — a `more_vert` icon button that opens a Material overlay menu.
 *
 * Purely presentational: receives items as input, emits the selected item key.
 * No routing, no service injection, no business logic.
 *
 * CSS contract: relies on --color-error from the host theme.
 * The danger variant is styled via a global class injected through MatMenu panelClass.
 *
 * The trigger is a native `<button dsIconButton>` (the reference icon button): this component adds the menu
 * responsibility only and delegates the look. Layouts that need a bigger trigger set `--ds-icon-button-size` on it.
 *
 * @example
 * <ds-kebab-menu [items]="menuItems" (itemSelected)="onAction($event)" />
 *
 * @example Row action, small trigger (32 px)
 * <ds-kebab-menu [items]="menuItems" appearance="inline" (itemSelected)="onAction($event)" />
 */
@Component({
  selector: 'ds-kebab-menu',
  standalone: true,
  imports: [IconButtonDirective, MatDivider, MatIcon, MatMenuModule],
  templateUrl: './kebab-menu.component.html',
  styleUrl: './kebab-menu.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class KebabMenuComponent implements AfterViewInit {
  @Input({ required: true }) items!: KebabMenuItem[]

  /** Accessible name and tooltip of the trigger button. Say what the menu acts on when several are shown. */
  @Input() label = 'More actions'

  /** Optional automation identifier forwarded to the trigger button as `data-track`. */
  @Input() trackId: string | null = null

  /**
   * Size of the trigger. `inline`: 32 px (row action); `default`: 40 px.
   */
  @Input() appearance: KebabMenuAppearance = 'default'

  /** Emits the `key` of the selected menu item. */
  @Output() itemSelected = new EventEmitter<string>()

  /** Emits when the menu has closed, after the focus went back to the trigger. */
  @Output() closed = new EventEmitter<void>()

  @ViewChild('menu') private menu!: MatMenu

  ngAfterViewInit(): void {
    this.menu.panelClass = 'ds-kebab-panel'
  }

  protected onItemClick(key: string): void {
    this.itemSelected.emit(key)
  }
}
