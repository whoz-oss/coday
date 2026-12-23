import { ExchangeFileEntryScopeEnum, PROJECT_SCOPE } from '@whoz-oss/agentos-api-client'
import { ExchangeFileRef } from '../../services/exchange-state.service'
import { ToolCall } from './case-chat.models'

/**
 * The exchange tools that write a file. The prefixes mirror ExchangeIntegrationTypes.CASE_CONFIG_NAME,
 * NAMESPACE_CONFIG_NAME and PROJECT_CONFIG_NAME (backend), like `exchangeMutationScope`.
 */
const WRITING_EXCHANGE_TOOL = /^(case|namespace|project)-exchange__(editFiles|moveFile|copyFile|embedImages)$/

/** The service-side tool that copies or moves a file between the scopes of the case. */
const TRANSFER_EXCHANGE_TOOL = 'exchange__transferFile'

/** Path relative to the scope root, as the exchange REST `path` parameter reads it; null when it is unusable. */
function normalisedPath(raw: unknown): string | null {
  if (typeof raw !== 'string') return null
  const path = raw.trim().replace(/^(\.?\/)+/, '')
  if (!path || path.split('/').includes('..')) return null
  return path
}

/**
 * The exchange files a tool call wrote: every `edits[].path` of a successful
 * `<case|namespace|project>-exchange__editFiles`,
 * the `to` of a successful `moveFile` or `copyFile`, the `output` (else the `path`) of a successful `embedImages`, and
 * the `to` of a successful `exchange__transferFile`, in its `toScope`. Empty for anything else (pending, failed, other
 * tools, unparsable arguments). Paths are normalised (leading `./` and `/` removed), deduplicated, in argument order;
 * empty paths and paths with a `..` segment are dropped.
 */
export function writtenExchangeFiles(
  toolName: string,
  args: string | null,
  success: boolean | undefined
): ExchangeFileRef[] {
  if (success !== true || args === null) return []
  const match = WRITING_EXCHANGE_TOOL.exec(toolName)
  if (!match && toolName !== TRANSFER_EXCHANGE_TOOL) return []
  let parsed: unknown
  try {
    parsed = JSON.parse(args)
  } catch {
    return []
  }
  if (parsed === null || typeof parsed !== 'object') return []
  const input = parsed as {
    edits?: unknown
    to?: unknown
    toScope?: unknown
    path?: unknown
    output?: unknown
  }
  let scope: ExchangeFileRef['scope']
  const candidates: unknown[] = []
  if (match === null) {
    if (input.toScope === 'case') scope = ExchangeFileEntryScopeEnum.CASE
    else if (input.toScope === 'namespace') scope = ExchangeFileEntryScopeEnum.NAMESPACE
    else if (input.toScope === 'project') scope = PROJECT_SCOPE
    else return []
    candidates.push(input.to)
  } else {
    scope =
      match[1] === 'case'
        ? ExchangeFileEntryScopeEnum.CASE
        : match[1] === 'project'
          ? PROJECT_SCOPE
          : ExchangeFileEntryScopeEnum.NAMESPACE
    switch (match[2]) {
      case 'editFiles':
        if (!Array.isArray(input.edits)) return []
        for (const edit of input.edits) {
          if (edit !== null && typeof edit === 'object') candidates.push((edit as { path?: unknown }).path)
        }
        break
      case 'embedImages':
        candidates.push(typeof input.output === 'string' && input.output.trim() ? input.output : input.path)
        break
      default:
        candidates.push(input.to)
    }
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
