import * as fs from 'node:fs'
import * as path from 'node:path'

/**
 * WZ-36919 (DS 07): one icon font, Material Symbols Outlined, in the Coday client and in the Factory cockpit. The classic
 * Material Icons and Material Icons Outlined fonts (and their classes) are gone from `apps/` and `libs/`.
 */
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')

const INDEX_HTML: Record<string, string> = {
  client: 'apps/client/src/index.html',
  'factory-cockpit': 'apps/factory-cockpit/src/index.html',
}

const SKIPPED_DIRS = new Set(['node_modules', 'dist', '.angular', '.nx', 'coverage'])
const SCANNED_EXTENSIONS = new Set(['.html', '.ts', '.scss'])

/** What the old icon fonts leave behind: their classes, their Google Fonts family and their CSS font family. */
const OLD_FAMILY = /material-icons|Material\+Icons|['"]Material Icons/i

function filesUnder(dir: string): string[] {
  const found: string[] = []
  for (const entry of fs.readdirSync(path.join(REPO_ROOT, dir), { withFileTypes: true })) {
    if (SKIPPED_DIRS.has(entry.name)) continue
    const relative = `${dir}/${entry.name}`
    if (entry.isDirectory()) found.push(...filesUnder(relative))
    else if (SCANNED_EXTENSIONS.has(path.extname(entry.name))) found.push(relative)
  }
  return found
}

function iconFontLinks(html: string): string[] {
  const links = html.match(/<link\b[^>]*>/g) ?? []
  return links.filter((link) => /fonts\.googleapis\.com/.test(link) && /Material\+(Symbols|Icons)/i.test(link))
}

describe('one icon font: Material Symbols Outlined', () => {
  describe.each(Object.entries(INDEX_HTML))('%s index.html', (_app, file) => {
    const links = iconFontLinks(fs.readFileSync(path.join(REPO_ROOT, file), 'utf8'))

    it('loads exactly one icon font stylesheet', () => {
      expect(links).toHaveLength(1)
    })

    it('loads Material Symbols Outlined with display=block, never a classic Material Icons family', () => {
      expect(links[0]).toContain('family=Material+Symbols+Outlined')
      expect(links[0]).toContain('display=block')
    })
  })

  it('loads the same stylesheet in both apps', () => {
    const hrefs = Object.values(INDEX_HTML).map((file) => {
      const [link] = iconFontLinks(fs.readFileSync(path.join(REPO_ROOT, file), 'utf8'))
      return link === undefined ? undefined : /href="([^"]+)"/.exec(link)?.[1]
    })
    expect(hrefs[0]).toBeDefined()
    expect(hrefs[0]).toBe(hrefs[1])
  })

  it('leaves no reference to the classic Material Icons fonts in apps/ and libs/', () => {
    const offenders = [...filesUnder('apps'), ...filesUnder('libs')].filter((file) =>
      OLD_FAMILY.test(fs.readFileSync(path.join(REPO_ROOT, file), 'utf8'))
    )
    expect(offenders).toEqual([])
  })
})
