import { ChangeDetectionStrategy, Component, inject } from '@angular/core'
import { FormsModule } from '@angular/forms'
import { DS_PAGE_KIT, TableDirective } from '@whoz-oss/design-system'
import { CostPipe } from '../../pipes/cost.pipe'
import { NamespaceUsageReport } from '../namespace-usage/namespace-usage-report'

@Component({
  selector: 'agentos-namespace-cost',
  imports: [FormsModule, CostPipe, DS_PAGE_KIT, TableDirective],
  templateUrl: './namespace-cost.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
  providers: [NamespaceUsageReport],
})
export class NamespaceCostComponent {
  readonly report = inject(NamespaceUsageReport)
}
