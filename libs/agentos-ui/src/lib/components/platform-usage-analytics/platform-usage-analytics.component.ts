import { ChangeDetectionStrategy, Component } from '@angular/core'
import { UsageDashboardComponent } from '../usage-dashboard/usage-dashboard.component'

/** Platform level of the usage dashboards: the whole platform, super-admin only (the server decides). */
@Component({
  selector: 'agentos-platform-usage-analytics',
  imports: [UsageDashboardComponent],
  template: `
    <agentos-usage-dashboard
      scope="platform"
      heading="Usage analytics"
      description="LLM usage across the whole platform."
    />
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PlatformUsageAnalyticsComponent {}
