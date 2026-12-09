import { ChangeDetectionStrategy, Component, computed, inject, input } from '@angular/core'
import { MarkdownRendererService } from '../../../services/markdown-renderer.service'
import { AgentosCaseRefsDirective } from '../../case-reference/agentos-case-refs.directive'
import { DelegationResult } from '../models/delegation.models'
@Component({
  selector: 'agentos-delegation-result',
  imports: [AgentosCaseRefsDirective],
  templateUrl: './delegation-result.component.html',
  styleUrl: './delegation-result.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class DelegationResultComponent {
  readonly result = input.required<DelegationResult>()
  private readonly markdown = inject(MarkdownRendererService)
  protected readonly html = computed(() =>
    // Read-only preview: no copy button.
    this.markdown.render(this.result().result ?? this.result().error ?? 'No result returned.', { copyButton: false })
  )
}
