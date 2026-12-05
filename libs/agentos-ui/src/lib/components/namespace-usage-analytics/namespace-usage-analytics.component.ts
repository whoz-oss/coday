import { ChangeDetectionStrategy, Component, inject } from '@angular/core'
import { ActivatedRoute } from '@angular/router'
import { UsageDashboardComponent } from '../usage-dashboard/usage-dashboard.component'

/** Namespace level of the usage dashboards, for the admins of the namespace (the server decides). */
@Component({
  selector: 'agentos-namespace-usage-analytics',
  imports: [UsageDashboardComponent],
  template: `
    <agentos-usage-dashboard
      scope="namespace"
      [namespaceId]="namespaceId"
      heading="Analytics"
      description="Visual overview of LLM usage across this namespace."
    />
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NamespaceUsageAnalyticsComponent {
  protected readonly namespaceId = inject(ActivatedRoute).snapshot.params['namespaceId'] as string
}
