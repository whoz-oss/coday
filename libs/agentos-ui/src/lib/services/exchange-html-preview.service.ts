import { Injectable } from '@angular/core'
import { EXCHANGE_PREVIEW_TAB_PREFIX, sameOriginPreviewUrl } from '@whoz-oss/exchange-preview'
import { PDF_MIME_TYPE } from './exchange-content.utils'

/** How long the blob URL of a PDF lives: revoking too early can break the load of the new tab. */
export const HTML_PREVIEW_URL_TTL_MS = 60_000

/**
 * Opens a file in a new browser tab, without downloading it.
 *
 * Kept in a tiny injectable so the window / Blob side effects can be mocked in tests.
 */
@Injectable({ providedIn: 'root' })
export class ExchangeHtmlPreviewService {
  /**
   * Opens the tab page of an HTML preview (`htmlPreviewTabUrl`): a page of the server that only frames the preview,
   * under the same sandbox and policy as the preview of the app. Must be called synchronously from a click handler, or
   * popup blockers will refuse the new tab.
   *
   * Only a same-origin tab URL is opened: the raw file is never opened in a tab of its own, and never from a `blob:` or
   * `data:` URL, which would run with the origin of the app.
   */
  openInNewTab(tabUrl: string): void {
    const url = sameOriginPreviewUrl(tabUrl, window.location.origin, EXCHANGE_PREVIEW_TAB_PREFIX)
    if (!url) return
    window.open(url, '_blank', 'noopener')
  }

  /**
   * Opens a PDF in a new tab from a dedicated object URL (the one of the preview is owned, and revoked, by the shell).
   * Same rules as above: synchronous in the click handler, URL revoked after a delay.
   *
   * Only `application/pdf` is accepted: the tab renders the blob straight in the browser's PDF viewer, which is
   * only safe for a PDF. Any other type (HTML in particular) would run with the origin of the app, and is refused.
   */
  openBlobInNewTab(blob: Blob): void {
    if (blob.type !== PDF_MIME_TYPE) return
    const url = URL.createObjectURL(blob)
    window.open(url, '_blank', 'noopener')
    setTimeout(() => URL.revokeObjectURL(url), HTML_PREVIEW_URL_TTL_MS)
  }
}
