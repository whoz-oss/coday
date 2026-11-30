import { ExchangeFileEntryScopeEnum } from '@whoz-oss/agentos-api-client'
import { ExchangeFileRef } from '../../services/exchange-state.service'
import { ToolCall } from './case-chat.models'

/**
 * The exchange tools that write a file. The prefixes mirror ExchangeIntegrationTypes.CASE_CONFIG_NAME and
 * NAMESPACE_CONFIG_NAME (backend), like `exchangeMutationScope`.
 */
const WRITING_EXCHANGE_TOOL = /^(case|namespace)-exchange__(editFiles|moveFile)$/

/** Path relative to the scope root, as the exchange REST `path` parameter reads it; null when it is unusable. */
function normalisedPath(raw: unknown): string | null {
  if (typeof raw !== 'string') return null
  const path = raw.trim().replace(/^(\.?\/)+/, '')
  if (!path || path.split('/').includes('..')) return null
  return path
}

/**
 * The exchange files a tool call wrote: every `edits[].path` of a successful `<case|namespace>-exchange__editFiles`,
 * the `to` of a successful `<case|namespace>-exchange__moveFile`. Empty for anything else (pending, failed, other
 * tools, unparsable arguments). Paths are normalised (leading `./` and `/` removed), deduplicated, in argument order;
 * empty paths and paths with a `..` segment are dropped.
 */
export function writtenExchangeFiles(
  toolName: string,
  args: string | null,
  success: boolean | undefined
): ExchangeFileRef[] {
  const match = WRITING_EXCHANGE_TOOL.exec(toolName)
  if (!match || success !== true || args === null) return []
  let parsed: unknown
  try {
    parsed = JSON.parse(args)
  } catch {
    return []
  }
  if (parsed === null || typeof parsed !== 'object') return []
  const scope = match[1] === 'case' ? ExchangeFileEntryScopeEnum.CASE : ExchangeFileEntryScopeEnum.NAMESPACE
  const input = parsed as { edits?: unknown; to?: unknown }
  const candidates: unknown[] = []
  if (match[2] === 'editFiles') {
    if (!Array.isArray(input.edits)) return []
    for (const edit of input.edits) {
      if (edit !== null && typeof edit === 'object') candidates.push((edit as { path?: unknown }).path)
    }
  } else {
    candidates.push(input.to)
  }
  const files: ExchangeFileRef[] = []
  for (const candidate of candidates) {
    const path = normalisedPath(candidate)
    if (path !== null && !files.some((file) => file.path === path)) files.push({ scope, path })
  }
  return files
}

/** The files written by a run of calls (a tool group), deduplicated by scope and path, in call order. */
export function writtenFilesOfCalls(calls: readonly ToolCall[]): ExchangeFileRef[] {
  const files: ExchangeFileRef[] = []
  for (const call of calls) {
    for (const file of call.writtenFiles ?? []) {
      if (!files.some((known) => known.scope === file.scope && known.path === file.path)) files.push(file)
    }
  }
  return files
}
