import { DecimalPipe } from '@angular/common'
import { ChangeDetectionStrategy, Component, inject } from '@angular/core'
import { FormsModule } from '@angular/forms'
import { DS_PAGE_KIT, TableDirective } from '@whoz-oss/design-system'
import { NamespaceUsageReport } from './namespace-usage-report'

@Component({
  selector: 'agentos-namespace-usage',
  imports: [DecimalPipe, FormsModule, DS_PAGE_KIT, TableDirective],
  templateUrl: './namespace-usage.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
  providers: [NamespaceUsageReport],
})
export class NamespaceUsageComponent {
  readonly report = inject(NamespaceUsageReport)
}
