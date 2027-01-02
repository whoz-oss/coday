import { ExchangeFileEntryScopeEnum, PROJECT_SCOPE } from '@whoz-oss/agentos-api-client'
import { exchangePreviewTabUrl, exchangePreviewUrl, type ExchangePreviewScope } from '@whoz-oss/exchange-preview'
import type { ExchangeFileRef } from './exchange-state.service'

/**
 * Where the sandboxed preview of an HTML file is served. The server reads the file (through AgentOS, which decides who
 * may) and serves what is SAVED: a URL has no access to what is in the memory of the browser. So the preview of a file
 * is only ever reloaded to show saved content; the unsaved edits of the viewer live in its frame (see the viewer).
 */

function previewScopeOf(scope: ExchangeFileRef['scope']): ExchangePreviewScope {
  if (scope === ExchangeFileEntryScopeEnum.CASE) return 'case'
  if (scope === PROJECT_SCOPE) return 'project'
  return 'namespace'
}

/** The URL of the frame that previews [file] (`bridge`: with the selection and edit bridge of the viewer). */
export function htmlPreviewUrl(
  file: ExchangeFileRef,
  ownerId: string,
  options: { bridge?: boolean; version?: number } = {}
): string {
  return exchangePreviewUrl(previewScopeOf(file.scope), ownerId, file.path, options)
}

/** The URL of the page that shows the preview of [file] in a tab of its own. */
export function htmlPreviewTabUrl(file: ExchangeFileRef, ownerId: string): string {
  return exchangePreviewTabUrl(previewScopeOf(file.scope), ownerId, file.path)
}
