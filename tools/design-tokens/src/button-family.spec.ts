import * as fs from 'node:fs'
import * as path from 'node:path'

/**
 * WZ-36924 (DS 08): the buttons of AgentOS, the Factory cockpit and Welcome are drawn by two reference primitives, `dsButton`
 * (text) and `dsIconButton` (icon). No local presentation copy is left in `apps/` and `libs/`: no cockpit `sf-*` button
 * variant, no Material button, no `.btn*` class, no `ds-button--icon`, no `action-btn` / `confirm-btn-danger` mixin and no
 * `--ds-kebab-size` hook. `apps/desktop` (Electron static pages with their own markup) is out of this family.
 */
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')

const SKIPPED_DIRS = new Set(['node_modules', 'dist', '.angular', '.nx', 'coverage', 'desktop'])
const SCANNED_EXTENSIONS = new Set(['.html', '.ts', '.scss'])

const FORBIDDEN: ReadonlyArray<{ name: string; pattern: RegExp }> = [
  { name: 'a cockpit sf-* button variant', pattern: /\bsf-(primary|secondary|danger|ghost)\b/ },
  { name: 'a Material button', pattern: /mat-(flat|stroked|raised|icon)-button/ },
  { name: 'a Material text button', pattern: /\bmat-button\b(?!-)/ },
  { name: 'a .btn / .btn-primary / .btn-icon class', pattern: /class="btn\b|\bbtn-primary\b|\bbtn-icon\b/ },
  { name: 'the removed ds-button--icon variants', pattern: /ds-button--icon/ },
  { name: 'the removed action-btn / confirm-btn-danger mixins', pattern: /action-btn\(|confirm-btn-danger/ },
  { name: 'the removed --ds-kebab-size hook', pattern: /--ds-kebab-size/ },
]

function filesUnder(dir: string): string[] {
  const found: string[] = []
  for (const entry of fs.readdirSync(path.join(REPO_ROOT, dir), { withFileTypes: true })) {
    if (SKIPPED_DIRS.has(entry.name)) continue
    const relative = `${dir}/${entry.name}`
    if (entry.isDirectory()) found.push(...filesUnder(relative))
    else if (SCANNED_EXTENSIONS.has(path.extname(entry.name)) && !entry.name.endsWith('.spec.ts')) found.push(relative)
  }
  return found
}

const SOURCES = [...filesUnder('apps'), ...filesUnder('libs')]

describe('one text button and one icon button, no local copy', () => {
  it('scans the sources of apps/ and libs/', () => {
    expect(SOURCES.length).toBeGreaterThan(100)
  })

  it.each(FORBIDDEN)('leaves $name nowhere in apps/ and libs/', ({ pattern }) => {
    const offenders = SOURCES.filter((file) => pattern.test(fs.readFileSync(path.join(REPO_ROOT, file), 'utf8')))
    expect(offenders).toEqual([])
  })

  it('ships the two reference primitives', () => {
    const directive = (file: string): string =>
      fs.readFileSync(path.join(REPO_ROOT, 'libs/design-system/src/lib/components', file), 'utf8')
    expect(directive('button/button.directive.ts')).toContain("selector: 'button[dsButton], a[dsButton]'")
    expect(directive('icon-button/icon-button.directive.ts')).toContain(
      "selector: 'button[dsIconButton], a[dsIconButton]'"
    )
  })
})
