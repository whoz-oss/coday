import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { IconButtonDirective } from '@whoz-oss/design-system'

@Component({
  selector: 'agentos-table-filter',
  imports: [IconButtonDirective],
  templateUrl: './table-filter.component.html',
  styleUrl: './table-filter.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class TableFilterComponent {
  readonly query = input('')
  readonly label = input('Filter list')
  readonly placeholder = input('Filter…')
  readonly queryChange = output<string>()
}
