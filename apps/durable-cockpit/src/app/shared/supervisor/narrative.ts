/** One block of a narrative: a paragraph, or a list. Each line is a list of text runs, `bold` for what was written between `**`. */
export interface NarrativeRun {
  text: string
  bold: boolean
}

export type NarrativeBlock = { kind: 'paragraph'; runs: NarrativeRun[] } | { kind: 'list'; items: NarrativeRun[][] }

function runsOf(line: string): NarrativeRun[] {
  return line
    .split('**')
    .map((text, index) => ({ text, bold: index % 2 === 1 }))
    .filter((run) => run.text.length > 0)
}

/**
 * The little markdown the supervisor narrative uses: paragraphs, `- ` bullet lists and `**bold**`. Nothing else is interpreted (no HTML, no links),
 * so the text of a ticket that ends up in a narrative can never inject markup.
 */
export function narrativeBlocks(markdown: string | undefined): NarrativeBlock[] {
  const blocks: NarrativeBlock[] = []
  for (const raw of (markdown ?? '').split('\n')) {
    const line = raw.trimEnd()
    if (!line.trim()) continue
    const bullet = /^\s*[-*]\s+(.*)$/.exec(line)
    const last = blocks[blocks.length - 1]
    if (bullet) {
      const item = runsOf(bullet[1] ?? '')
      if (last?.kind === 'list') last.items.push(item)
      else blocks.push({ kind: 'list', items: [item] })
    } else {
      blocks.push({ kind: 'paragraph', runs: runsOf(line.trim()) })
    }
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
