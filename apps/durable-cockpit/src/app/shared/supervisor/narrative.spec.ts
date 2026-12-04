import { formatDuration, formatTokens, narrativeBlocks, toolCallIcon } from './narrative'

describe('narrativeBlocks', () => {
  it('reads paragraphs, bullet lists and bold, nothing else', () => {
    const blocks = narrativeBlocks(
      '**Bugs** · sweep 1 completed\n\n**Active / launched runs**\n- A-1 (Factory running)\n- B-2 (PR in review)\n\n**Strong signals**\n- <script>x</script>'
    )

    expect(blocks.map((b) => b.kind)).toEqual(['paragraph', 'paragraph', 'list', 'paragraph', 'list'])
    expect(blocks[0]).toEqual({
      kind: 'paragraph',
      runs: [
        { text: 'Bugs', bold: true },
        { text: ' · sweep 1 completed', bold: false },
      ],
    })
    const list = blocks[2]
    expect(list?.kind === 'list' && list.items.map((i) => i.map((r) => r.text).join(''))).toEqual([
      'A-1 (Factory running)',
      'B-2 (PR in review)',
    ])
    // Markup is plain text: the template prints it escaped.
    const last = blocks[4]
    expect(last?.kind === 'list' && last.items[0]?.[0]?.text).toBe('<script>x</script>')
  })

  it('has nothing for an empty narrative', () => {
    expect(narrativeBlocks(undefined)).toEqual([])
    expect(narrativeBlocks('  \n ')).toEqual([])
  })

  it('renders inline code, markdown tables, headings and fenced code blocks without interpreting HTML', () => {
    const blocks = narrativeBlocks(
      '### Etat du watch\n| Ticket | Statut |\n|---|---|\n| WZ-1 | `FIXING` |\n\n```bash\necho hi\n```'
    )

    expect(blocks.map((b) => b.kind)).toEqual(['heading', 'table', 'code'])
    const table = blocks[1]
    expect(table?.kind === 'table' && table.headers.map((h) => h.map((r) => r.text).join(''))).toEqual([
      'Ticket',
      'Statut',
    ])
    expect(table?.kind === 'table' && table.rows[0]?.[1]).toEqual([{ text: 'FIXING', bold: false, code: true }])
    const code = blocks[2]
    expect(code?.kind === 'code' && code.code).toBe('echo hi')
  })
})

describe('tool call pills', () => {
  it('names the icon of a tool, with a default for an unknown one', () => {
    expect(toolCallIcon('sequence_after')).toBe('low_priority')
    expect(toolCallIcon('start_workflow')).toBe('play_arrow')
    expect(toolCallIcon('ask_user')).toBe('help_outline')
    expect(toolCallIcon('complete_sweep')).toBe('task_alt')
    expect(toolCallIcon('whatever')).toBe('build')
  })

  it('formats the duration and the tokens', () => {
    expect(formatDuration(850)).toBe('850ms')
    expect(formatDuration(2400)).toBe('2.4s')
    expect(formatDuration(185_000)).toBe('3m 05s')
    expect(formatDuration(undefined)).toBeUndefined()
    expect(formatTokens(842)).toBe('842 tok')
    expect(formatTokens(12_300)).toBe('12.3k tok')
    expect(formatTokens(0)).toBeUndefined()
    expect(formatTokens(undefined)).toBeUndefined()
  })
})
