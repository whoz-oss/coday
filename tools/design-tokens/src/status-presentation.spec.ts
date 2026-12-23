import * as fs from 'node:fs'
import * as path from 'node:path'

/**
 * WZ-36926 (DS 10): every status is a `ds-status` and every category a `ds-tag`. The local copies (the cockpit status
 * chip, the key pill, the inline status tag mixin, the badge mixins, the white-on-fill badges, the per-feature status
 * spans) are gone from `apps/` and `libs/`: a business status maps to a tone in its consumer, never to a local look.
 */
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')

const SKIPPED_DIRS = new Set(['node_modules', 'dist', '.angular', '.nx', 'coverage'])
const SCANNED_EXTENSIONS = new Set(['.html', '.ts', '.scss'])

/** Names of the removed copies (regular expressions): none may come back in a template, a component or a stylesheet. */
const REMOVED_COPIES = [
  'sf-status-chip',
  'sf-chip',
  'status-tag',
  'badge-success',
  'badge-warning',
  'badge-error',
  'badge-info',
  'entity-card__badge(?!s)', // `entity-card__badges` (the container of the pills) stays
  'exchange-item__badge',
  '(?<![\\w-])pill--', // the removed `.pill` copy, not the BEM modifiers of other blocks (`recipient-pill--team`)
  '__tooltip-status',
  'environment__status--',
  'config-change__status--',
  'config-change__badge--secret',
  'state--passed',
  'wf-chip',
  'wf-archived-badge',
  'item-status',
]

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

describe('one status presentation: ds-status and ds-tag', () => {
  const files = [...filesUnder('apps'), ...filesUnder('libs')]

  it('scans the sources of both apps and libraries', () => {
    expect(files.length).toBeGreaterThan(100)
  })

  it.each(REMOVED_COPIES)('no template, component or stylesheet contains the removed copy "%s"', (copy) => {
    const pattern = new RegExp(copy)
    const offenders = files.filter((file) => pattern.test(fs.readFileSync(path.join(REPO_ROOT, file), 'utf8')))
    expect(offenders).toEqual([])
  })

  it('has deleted the badge mixins file and the cockpit status chip', () => {
    expect(fs.existsSync(path.join(REPO_ROOT, 'libs/design-system/src/styles/_badges.scss'))).toBe(false)
    expect(fs.existsSync(path.join(REPO_ROOT, 'apps/factory-cockpit/src/app/shared/ui/status-chip.component.ts'))).toBe(
      false
    )
  })
})
