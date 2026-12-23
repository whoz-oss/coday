import { Directive } from '@angular/core'

/** dsMenuSeparator — a rule between two groups of a dsMenu (`role="separator"`). */
@Directive({
  selector: '[dsMenuSeparator]',
  host: { role: 'separator', class: 'ds-menu-separator' },
})
export class MenuSeparatorDirective {}
