/** One inline span of a formatted narrative/chat line: plain text, `**bold**`, or `` `code` ``. */
export interface NarrativeRun {
  text: string
  bold: boolean
  code?: boolean
}

export type NarrativeBlock =
  | { kind: 'paragraph'; runs: NarrativeRun[] }
  | { kind: 'heading'; level: number; runs: NarrativeRun[] }
  | { kind: 'list'; items: NarrativeRun[][] }
  | { kind: 'table'; headers: NarrativeRun[][]; rows: NarrativeRun[][][] }
  | { kind: 'code'; code: string }

function parseBold(segment: string): NarrativeRun[] {
  return segment
    .split('**')
    .map((text, index) => ({ text, bold: index % 2 === 1 }))
    .filter((run) => run.text.length > 0)
}

function runsOf(line: string): NarrativeRun[] {
  const runs: NarrativeRun[] = []
  const parts = line.split('`')
  parts.forEach((part, index) => {
    if (!part) return
    if (index % 2 === 1) {
      runs.push({ text: part, bold: false, code: true })
    } else {
      runs.push(...parseBold(part))
    }
  })
  return runs
}

function isTableSeparator(line: string): boolean {
  const trimmed = line.trim()
  return trimmed.includes('|') && /^\|?[\s:-]+\|[\s|:-]*$/.test(trimmed)
}

function splitTableRow(line: string): string[] {
  return line
    .trim()
    .replace(/^\|/, '')
    .replace(/\|$/, '')
    .split('|')
    .map((cell) => cell.trim())
}

/**
 * Safe markdown parser for supervisor narratives and chat replies: paragraphs, headings (`#`), `- ` / `* ` / `1. `
 * lists, GFM tables, fenced code blocks, `**bold**`, and `` `inline code` ``. No raw HTML or links are interpreted,
 * so untrusted text copied from tickets or logs can never inject markup.
 */
export function narrativeBlocks(markdown: string | undefined): NarrativeBlock[] {
  const blocks: NarrativeBlock[] = []
  const lines = (markdown ?? '').split('\n')
  let i = 0

  while (i < lines.length) {
    const raw = lines[i] ?? ''
    const line = raw.trimEnd()
    const trimmed = line.trim()

    if (!trimmed) {
      i++
      continue
    }

    // Fenced code block
    if (trimmed.startsWith('```')) {
      const codeLines: string[] = []
      i++
      while (i < lines.length && !(lines[i] ?? '').trim().startsWith('```')) {
        codeLines.push(lines[i] ?? '')
        i++
      }
      if (i < lines.length) i++ // consume closing fence
      blocks.push({ kind: 'code', code: codeLines.join('\n') })
      continue
    }

    // GFM table (header line + separator line)
    if (trimmed.includes('|') && i + 1 < lines.length && isTableSeparator(lines[i + 1] ?? '')) {
      const headers = splitTableRow(trimmed).map(runsOf)
      const rows: NarrativeRun[][][] = []
      i += 2
      while (i < lines.length) {
        const next = (lines[i] ?? '').trim()
        if (!next || !next.includes('|')) break
        rows.push(splitTableRow(next).map(runsOf))
        i++
      }
      blocks.push({ kind: 'table', headers, rows })
      continue
    }

    // Heading
    const heading = /^(#{1,4})\s+(.*)$/.exec(trimmed)
    if (heading) {
      blocks.push({ kind: 'heading', level: heading[1]?.length ?? 3, runs: runsOf(heading[2] ?? '') })
      i++
      continue
    }

    // Bullet or numbered list item
    const bullet = /^\s*(?:[-*]|\d+\.)\s+(.*)$/.exec(line)
    if (bullet) {
      const item = runsOf(bullet[1] ?? '')
      const last = blocks[blocks.length - 1]
      if (last?.kind === 'list') last.items.push(item)
      else blocks.push({ kind: 'list', items: [item] })
      i++
      continue
    }

    blocks.push({ kind: 'paragraph', runs: runsOf(trimmed) })
    i++
  }

  return blocks
}

/** Icon (Material) and tone of a tool call pill, from the tool and its status. */
export function toolCallIcon(tool: string): string {
  switch (tool) {
    case 'sequence_after':
      return 'low_priority'
    case 'start_workflow':
      return 'play_arrow'
    case 'ask_user':
      return 'help_outline'
    case 'complete_sweep':
      return 'task_alt'
    default:
      return 'build'
  }
}

/** A duration as a pill shows it: `850ms`, `2.4s`, `3m 05s`. */
export function formatDuration(ms: number | undefined): string | undefined {
  if (ms === undefined || ms < 0) return undefined
  if (ms < 1000) return `${Math.round(ms)}ms`
  if (ms < 60_000) return `${(ms / 1000).toFixed(1)}s`
  const minutes = Math.floor(ms / 60_000)
  const seconds = Math.round((ms % 60_000) / 1000)
  return `${minutes}m ${String(seconds).padStart(2, '0')}s`
}

/** Tokens as a pill shows them: `842 tok`, `12.3k tok`. */
export function formatTokens(tokens: number | undefined): string | undefined {
  if (!tokens || tokens <= 0) return undefined
  return tokens < 1000 ? `${tokens} tok` : `${(tokens / 1000).toFixed(1)}k tok`
}
