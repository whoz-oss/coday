import { inject, Pipe, PipeTransform } from '@angular/core'
import { SafeHtml } from '@angular/platform-browser'
import { MarkdownRendererService } from '../services/markdown-renderer.service'

/**
 * MarkdownPipe — converts a markdown string to sanitized SafeHtml.
 *
 * Pure pipe: re-runs only when the input reference changes. It is the template face of the one sanitized pipeline of
 * the app (`MarkdownRendererService`, marked then DOMPurify): same links, same code blocks, same remote image policy.
 *
 * Usage in template:
 *   <div [innerHTML]="text | agentosMarkdown"></div>
 */
@Pipe({
  name: 'agentosMarkdown',
  pure: true,
})
export class MarkdownPipe implements PipeTransform {
  private readonly markdown = inject(MarkdownRendererService)

  transform(value: string | null | undefined): SafeHtml {
    return this.markdown.render(value ?? '')
  }
}
