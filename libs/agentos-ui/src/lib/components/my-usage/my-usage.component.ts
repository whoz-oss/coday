import { ChangeDetectionStrategy, Component } from '@angular/core'
import { UsageDashboardComponent } from '../usage-dashboard/usage-dashboard.component'

/** User level of the usage dashboards: the usage of the signed-in user only, whoever they are. */
@Component({
  selector: 'agentos-my-usage',
  imports: [UsageDashboardComponent],
  template: `
    <agentos-usage-dashboard
      scope="me"
      heading="My usage"
      description="Your own LLM usage across your namespaces."
    />
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class MyUsageComponent {}
