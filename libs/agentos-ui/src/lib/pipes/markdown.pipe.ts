import { inject, Pipe, PipeTransform } from '@angular/core'
import { DomSanitizer, SafeHtml } from '@angular/platform-browser'
import { renderSanitizedMarkdown } from '../services/markdown-renderer.service'

/**
 * MarkdownPipe — converts a markdown string to sanitized SafeHtml.
 *
 * Pure pipe: re-runs only when the input reference changes. Delegates to `renderSanitizedMarkdown`, the single
 * Markdown pipeline of the UI (same links, same tables, same blocking of external resources), without copy buttons.
 * Tool descriptions can come from an external MCP server: they get the same protection as an agent answer.
 *
 * Usage in template:
 *   <div [innerHTML]="text | agentosMarkdown"></div>
 */
@Pipe({
  name: 'agentosMarkdown',
  pure: true,
})
export class MarkdownPipe implements PipeTransform {
  private readonly sanitizer = inject(DomSanitizer)

  transform(value: string | null | undefined): SafeHtml {
    if (!value) return ''
    // bypassSecurityTrustHtml is safe here: DOMPurify already stripped dangerous content.
    return this.sanitizer.bypassSecurityTrustHtml(renderSanitizedMarkdown(value, { copyButton: false }))
  }
}
