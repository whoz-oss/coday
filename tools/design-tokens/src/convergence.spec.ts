import * as fs from 'node:fs'
import * as path from 'node:path'

/**
 * WZ-36931 (DS 15): the convergence of WZ-36890 is locked. The orphans of the design-system family stay deleted, there is
 * one theme writer and one Material theme, no `--sf-*` nor glass token comes back, the family guards exist, and the
 * language metadata (cockpit `lang`, skin descriptions) stays English. The family specs own their own rules (removed
 * copies, allow-lists); this one only locks what they do not.
 * WZ-36987 (DS 16): the six deprecated colour aliases stay removed.
 */
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')

const SKIPPED_DIRS = new Set(['node_modules', 'dist', '.angular', '.nx', 'coverage'])
const SCANNED_EXTENSIONS = new Set(['.html', '.ts', '.scss'])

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

const read = (file: string): string => fs.readFileSync(path.join(REPO_ROOT, file), 'utf8')
const exists = (file: string): boolean => fs.existsSync(path.join(REPO_ROOT, file))

const isSpec = (file: string): boolean => file.endsWith('.spec.ts')

const ALL_SOURCES = [...filesUnder('apps'), ...filesUnder('libs')]
/** The sources the app ships: a spec may name what it asserts to be gone. */
const SHIPPED_SOURCES = ALL_SOURCES.filter((file) => !isSpec(file))

const DS_COMPONENTS = 'libs/design-system/src/lib/components'
const AGENTOS_COMPONENTS = 'libs/agentos-ui/src/lib/components'

// ── 1. The orphans stay deleted ─────────────────────────────────────────────────────────────────────────────────────

const DELETED_PATHS = [
  `${DS_COMPONENTS}/entity-list`,
  `${DS_COMPONENTS}/entity-card`,
  `${DS_COMPONENTS}/theme-picker`,
  `${AGENTOS_COMPONENTS}/header`,
  `${AGENTOS_COMPONENTS}/hello-agentos`,
  `${AGENTOS_COMPONENTS}/backend-status`,
  `${AGENTOS_COMPONENTS}/admin-home`,
  `${AGENTOS_COMPONENTS}/action-card`,
  `${AGENTOS_COMPONENTS}/agent-config-item`,
  `${AGENTOS_COMPONENTS}/ai-model-item`,
  `${AGENTOS_COMPONENTS}/ai-provider-item`,
  `${AGENTOS_COMPONENTS}/integration-config-item`,
  `${AGENTOS_COMPONENTS}/prompt-item`,
  `${AGENTOS_COMPONENTS}/scheduled-prompt-item`,
  `${AGENTOS_COMPONENTS}/user-group-item`,
  `${AGENTOS_COMPONENTS}/user-item`,
  'apps/factory-cockpit/src/app/features/placeholders',
  'libs/design-system/src/styles/_surfaces.scss',
]

// ── 3. One theme writer ─────────────────────────────────────────────────────────────────────────────────────────────

const THEME_WRITER = 'libs/design-system/src/lib/theme/theme.service.ts'

// ── 4. One Material theme ───────────────────────────────────────────────────────────────────────────────────────────

const MATERIAL_ADAPTER = 'libs/design-system/src/styles/_material-adapter.scss'

// ── 5. The family guards ────────────────────────────────────────────────────────────────────────────────────────────

const GUARDS = [
  'button-family',
  'dialog-family',
  'status-presentation',
  'field-family',
  'feedback-family',
  'menu-list-family',
  'panel-family',
  'icon-font',
]

// ── 6. The deprecated colour aliases stay removed (WZ-36987) ─────────────────────────────────────────────────────────

const REMOVED_ALIASES = ['red', 'red-deep', 'red-bg', 'color-primary', 'color-primary-hover', 'color-border']
const ALIAS = REMOVED_ALIASES.join('|')
/** A read `var(--x`, a declaration `--x:` or a quoted name `'--x'` (setProperty, [style.--x]); never `.card--red` nor `--color-border-light`. */
const ALIAS_USE = new RegExp(
  `var\\(\\s*--(?:${ALIAS})(?![\\w-])|(?:^|[\\s;{(])--(?:${ALIAS})\\s*:|['"\\[.]--(?:${ALIAS})(?![\\w-])`,
  'm'
)

describe('the convergence of the design system (WZ-36890)', () => {
  describe('orphans', () => {
    it.each(DELETED_PATHS)('%s stays deleted', (deleted) => {
      expect(exists(deleted)).toBe(false)
    })
  })

  describe('no --sf-* and no glass token', () => {
    it('declares and reads none, in any style, template or class of apps/ and libs/', () => {
      const offenders = SHIPPED_SOURCES.filter((file) => /--(sf|glass)-[\w-]/.test(read(file)))
      expect(offenders).toEqual([])
    })
  })

  describe('one theme service', () => {
    it('has DsThemeService as the only writer of <html data-theme>', () => {
      const writers = SHIPPED_SOURCES.filter((file) => /(set|remove)Attribute\(\s*['"]data-theme['"]/.test(read(file)))
      expect(writers).toEqual([THEME_WRITER])
    })

    it('has DsThemeService as the only injectable theme service', () => {
      const names = SHIPPED_SOURCES.filter((file) => file.endsWith('.ts')).flatMap((file) =>
        [
          ...read(file).matchAll(/@Injectable\((?:[^()]|\([^()]*\))*\)\s*(?:export\s+)?class\s+(\w*ThemeService)\b/g),
        ].map((match) => match[1])
      )
      expect(names).toEqual(['DsThemeService'])
    })
  })

  describe('one Material theme', () => {
    it('calls mat.theme( only in the shared adapter', () => {
      const callers = SHIPPED_SOURCES.filter((file) => file.endsWith('.scss')).filter((file) =>
        /mat\.theme\(/.test(read(file))
      )
      expect(callers).toEqual([MATERIAL_ADAPTER])
    })
  })

  describe('the guards of the families', () => {
    it.each(GUARDS)('%s has its spec', (guard) => {
      expect(exists(`tools/design-tokens/src/${guard}.spec.ts`)).toBe(true)
    })
  })

  describe('no deprecated colour alias', () => {
    it('reads or declares none of the six in any style, template or class of apps/ and libs/', () => {
      expect(SHIPPED_SOURCES.filter((file) => ALIAS_USE.test(read(file)))).toEqual([])
    })
  })

  describe('language', () => {
    it.each(['apps/factory-cockpit/src/index.html', 'apps/client/src/index.html'])('%s is lang="en"', (file) => {
      expect(/<html\b[^>]*\blang="en"/.test(read(file))).toBe(true)
    })

    it('has English skin descriptions', () => {
      // Read as text: the table is a TypeScript module of an Angular library, not a dependency of this tool.
      const descriptions = [...read(THEME_WRITER).matchAll(/description:\s*'([^']*)'/g)].map((match) => match[1] ?? '')
      expect(descriptions.length).toBeGreaterThanOrEqual(3)
      for (const description of descriptions) {
        expect(description).not.toMatch(/\b(Bleu|franc|formes|arrondies|Ambre|acier)\b/i)
      }
    })
  })
})
