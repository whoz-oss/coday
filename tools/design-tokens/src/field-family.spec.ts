import * as fs from 'node:fs'
import * as path from 'node:path'

/**
 * WZ-36927 (DS 11): the form fields of AgentOS, the Factory cockpit and Welcome are drawn by the design-system field
 * primitives (`ds-form-field` + `dsControl` / `dsCheck`, `ds-fieldset`, `ds-segmented`, `ds-slider`,
 * `ds-autocomplete-input`, `ds-json-schema-form`). No local field presentation copy is left in `apps/` and `libs/`, and
 * the ARIA wiring of a field (aria-describedby, aria-invalid, aria-required) is computed by the field, never written by a
 * page. Material fields (`matInput`, `mat-select`, `mat-checkbox`, `mat-slide-toggle`) stay. `apps/desktop` (Electron
 * static pages with their own markup) is out of this family.
 *
 * Search / filter fields are `ds-search-field` around a `dsControl`, in-row editors are plain `dsControl` (WZ-36966).
 */
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')

const SKIPPED_DIRS = new Set(['node_modules', 'dist', '.angular', '.nx', 'coverage', 'desktop'])
const SCANNED_EXTENSIONS = new Set(['.html', '.ts', '.scss'])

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
const TEMPLATE_SOURCES = SOURCES.filter((source) => !source.endsWith('.scss'))

const read = (file: string): string => fs.readFileSync(path.join(REPO_ROOT, file), 'utf8')

/** Block comments (JSDoc examples), HTML comments and line comments are not templates. */
const withoutComments = (text: string): string =>
  text
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/<!--[\s\S]*?-->/g, '')
    .replace(/^\s*\/\/.*$/gm, '')

/** A tag opening, quote-aware so that a `>` inside `(click)="a > b"` does not end it. */
const TAG = (name: string): RegExp => new RegExp(`<${name}\\b(?:[^>"']|"[^"]*"|'[^']*')*>`, 'g')

function classesOf(tag: string): string[] {
  const classes: string[] = []
  for (const match of tag.matchAll(/(?<![\w\]-])class="([^"]*)"/g)) {
    classes.push(...(match[1] ?? '').split(/\s+/).filter((name) => name && !name.includes('{{')))
  }
  for (const match of tag.matchAll(/\[class\.([\w-]+)\]/g)) classes.push(match[1] ?? '')
  return classes
}

interface FieldTag {
  file: string
  kind: 'input' | 'select' | 'textarea'
  tag: string
  classes: string[]
  inFamily: boolean
}

const IN_FAMILY = /\bdsControl\b|\bmatInput\b/

/** Whether the tag at `index` of `text` sits inside a `<label dsCheck ...>...</label>` block. */
function insideCheckLabel(text: string, index: number): boolean {
  const open = text.lastIndexOf('<label', index)
  if (open < 0) return false
  if (text.slice(open, index).includes('</label>')) return false
  const openTag = TAG('label')
  openTag.lastIndex = open
  const match = openTag.exec(text)
  return !!match && match.index === open && /\bdsCheck\b/.test(match[0])
}

function fieldTags(): FieldTag[] {
  const found: FieldTag[] = []
  for (const file of TEMPLATE_SOURCES) {
    const text = withoutComments(read(file))
    for (const kind of ['input', 'select', 'textarea'] as const) {
      for (const match of text.matchAll(TAG(kind))) {
        const tag = match[0]
        if (/\btype="(file|hidden)"/.test(tag)) continue
        const isCheck = /\btype="(checkbox|radio)"/.test(tag)
        found.push({
          file,
          kind,
          tag,
          classes: classesOf(tag),
          inFamily: IN_FAMILY.test(tag) || (isCheck && insideCheckLabel(text, match.index ?? 0)),
        })
      }
    }
  }
  return found
}

const FIELDS = fieldTags()

// ── 1. Allow-list: every field is in the family or exempted with a reason ───────────────────────────────────────────────────

const COMPOSER = 'composer or editor surface, not a form field'
const ROW_SELECTION = 'row selection (menus and lists family)'

/** The fields that are NOT in the family, by class, with the reason. This map is the "open" part of the inventory. */
const EXEMPT: Readonly<Record<string, string>> = {
  // composers
  'case-chat__input': COMPOSER,
  'case-home__input': COMPOSER,
  'message-editor__input': COMPOSER,
  'selection-composer__input': COMPOSER,
  'exchange-content-viewer__editor': COMPOSER,
  // rows
  'exchange-item__select': ROW_SELECTION,
}

/** Fields with no usable class, exempted by file. */
const EXEMPT_FILES: Readonly<Record<string, string>> = {
  'libs/agentos-ui/src/lib/components/case-home/case-home.component.html':
    'worktree checkbox of the composer toolbar (' + COMPOSER + ')',
}

// ── 4. R1: a class kept on a dsControl is a hook or a layout rule, never a look ───────────────────────────────────────

const R1_ALLOWED = [/^flex(-.*)?$/, /^margin(-.*)?$/, /^align-self$/, /^order$/, /^grid-.*$/, /^max-width$/]

// Placement of an in-row editor over the line it replaces (WZ-36966): position, offsets, a centring translate, z-index.
const R1_PLACEMENT = [/^inset(-.*)?$/, /^(top|bottom|left|right)$/, /^z-index$/]

function isAllowedDeclaration(prop: string, value: string): boolean {
  const v = value.trim()
  if (R1_ALLOWED.some((pattern) => pattern.test(prop))) return true
  if (R1_PLACEMENT.some((pattern) => pattern.test(prop))) return true
  if (prop === 'position' && (v === 'absolute' || v === 'relative')) return true
  if (prop === 'transform' && /^translateY\(-?\d+%\)$/.test(v)) return true
  if (prop === 'width' && (v === '100%' || v === 'auto')) return true
  if (prop === 'min-width' && v === '0') return true
  return false
}

/** The resolved selectors of a postcss rule, `&` replaced by its parents. */
function resolvedSelectors(rule: any): string[] {
  let parents: string[] = ['']
  const chain: any[] = []
  for (let node = rule; node && node.type !== 'root'; node = node.parent) if (node.type === 'rule') chain.unshift(node)
  for (const ancestor of chain) {
    const own = String(ancestor.selector)
      .split(',')
      .map((selector: string) => selector.trim())
    parents = parents.flatMap((parent) =>
      own.map((selector: string) =>
        selector.includes('&') ? selector.replace(/&/g, parent) : `${parent} ${selector}`.trim()
      )
    )
  }
  return parents
}

function r1Violations(folder: string, classes: ReadonlySet<string>): string[] {
  const postcssScss = require('postcss-scss')
  const violations: string[] = []
  const scssFiles = fs
    .readdirSync(path.join(REPO_ROOT, folder))
    .filter((name) => name.endsWith('.scss'))
    .map((name) => `${folder}/${name}`)
  for (const file of scssFiles) {
    postcssScss.parse(read(file)).walkRules((rule: any) => {
      for (const selector of resolvedSelectors(rule)) {
        const subject = selector.split(/[\s>+~]+/).pop() ?? ''
        for (const cls of classes) {
          if (!new RegExp(`\\.${cls}(?![\\w-])`).test(subject)) continue
          rule.each((child: any) => {
            if (child.type !== 'decl') return
            if (!isAllowedDeclaration(child.prop, child.value)) {
              violations.push(`${file}:${child.source?.start?.line} .${cls} sets \`${child.prop}\``)
            }
          })
        }
      }
    })
  }
  return [...new Set(violations)]
}

// ── 3. Deny-list of the removed local copies ──────────────────────────────────────────────────────────────────────

const FORBIDDEN: ReadonlyArray<{ name: string; pattern: RegExp; except?: readonly string[] }> = [
  { name: 'a `.field__input`', pattern: /(?<![\w-])field__input(?![\w-])/ },
  { name: 'a `.context-field`', pattern: /(?<![\w-])context-field(?![\w-])/ },
  {
    name: 'a `.context-label` on a field',
    pattern: /(?<![\w-])context-label(?![\w-])/,
    // The event log shows the context of an event on a span: it is not a form field label.
    except: [
      'apps/factory-cockpit/src/app/features/session/event-log/event-log.component.html',
      'apps/factory-cockpit/src/app/features/session/event-log/event-log.component.scss',
    ],
  },
  { name: 'a `.context-help`', pattern: /(?<![\w-])context-help(?![\w-])/ },
  { name: 'the removed `.ds-field__input`', pattern: /ds-field__input/ },
  { name: 'the removed `.ds-field__select`', pattern: /ds-field__select/ },
  { name: 'the removed `.ds-field__textarea`', pattern: /ds-field__textarea/ },
  { name: 'the removed `.ds-field__checkbox`', pattern: /ds-field__checkbox/ },
  { name: 'the removed `__input--duplicate`', pattern: /__input--duplicate/ },
  { name: 'the removed `.new-project-dialog__input`', pattern: /new-project-dialog__input/ },
  { name: 'the removed `.delete-project-dialog__input`', pattern: /delete-project-dialog__input/ },
  { name: 'the removed `.continue-case-dialog__select`', pattern: /continue-case-dialog__select/ },
  { name: 'the removed compact autocomplete', pattern: /autocomplete-container--compact/ },
  { name: 'the `ds-control` class written without the directive', pattern: /class="ds-control(?![\w-])/ },
  { name: 'the removed global `.input` class', pattern: /class="input(?![\w-])/ },
  { name: 'a `.input` rule (the global input is removed)', pattern: /(?<![\w-])\.input\s*\{/ },
  { name: 'the removed `table-filter__icon`', pattern: /table-filter__icon/ },
  { name: 'the removed `table-filter__label`', pattern: /table-filter__label/ },
  { name: 'the removed `entity-list__search-wrap`', pattern: /entity-list__search-wrap/ },
  { name: 'the removed `entity-list__search-icon`', pattern: /entity-list__search-icon/ },
  { name: 'the removed `exchange-drawer__filter-icon`', pattern: /exchange-drawer__filter-icon/ },
  { name: 'the removed `model-effort__search-icon`', pattern: /model-effort__search-icon/ },
  { name: 'the removed `mobile-drawer__search-icon`', pattern: /mobile-drawer__search-icon/ },
  { name: 'the removed `header-edit-input`', pattern: /header-edit-input/ },
]

describe('one field look, no local copy', () => {
  it('scans the sources of apps/ and libs/', () => {
    expect(SOURCES.length).toBeGreaterThan(100)
  })

  it('finds the fields of the templates', () => {
    expect(FIELDS.length).toBeGreaterThan(150)
    expect(FIELDS.filter((field) => field.inFamily).length).toBeGreaterThan(150)
  })

  it('has a reason for every exemption', () => {
    for (const [key, reason] of [...Object.entries(EXEMPT), ...Object.entries(EXEMPT_FILES)]) {
      expect({ key, reason: reason.trim() }).not.toEqual({ key, reason: '' })
    }
  })

  it('has every input, select and textarea on dsControl, matInput or dsCheck, or exempted', () => {
    const offenders = FIELDS.filter(
      (field) =>
        !field.inFamily &&
        EXEMPT_FILES[field.file] === undefined &&
        !field.classes.some((cls) => EXEMPT[cls] !== undefined)
    ).map((field) => `${field.file}: <${field.kind}> ${field.classes.join(' ') || '(no class)'}`)
    expect([...new Set(offenders)]).toEqual([])
  })

  it.each(FORBIDDEN)('leaves $name nowhere in apps/ and libs/', ({ pattern, except }) => {
    const offenders = SOURCES.filter((file) => !except?.includes(file) && pattern.test(withoutComments(read(file))))
    expect(offenders).toEqual([])
  })

  it('gives a ds-form-field that labels a single control the id of that control', () => {
    const offenders: string[] = []
    for (const file of TEMPLATE_SOURCES) {
      const text = withoutComments(read(file))
      for (const match of text.matchAll(TAG('ds-form-field'))) {
        const tag = match[0]
        if (!/(?<![\w-])\[?label\]?=/.test(tag) || /\[?controlId\]?=/.test(tag)) continue
        const start = (match.index ?? 0) + tag.length
        const end = text.indexOf('</ds-form-field>', start)
        const content = text.slice(start, end < 0 ? undefined : end)
        // A group (a list of rows) is labelled as a group, without controlId.
        if (content.includes('@for')) continue
        const controls = [
          ...content.matchAll(TAG('input')),
          ...content.matchAll(TAG('select')),
          ...content.matchAll(TAG('textarea')),
        ]
          .map((control) => control[0])
          .filter((control) => /\bdsControl\b/.test(control))
        if (controls.length === 1) offenders.push(`${file}: ${tag.replace(/\s+/g, ' ')}`)
      }
    }
    expect(offenders).toEqual([])
  })

  it('keeps on a dsControl a class that is a hook or a layout rule, never a look (R1)', () => {
    const byFolder = new Map<string, Set<string>>()
    for (const field of FIELDS.filter((candidate) => /\bdsControl\b/.test(candidate.tag))) {
      const folder = field.file.slice(0, field.file.lastIndexOf('/'))
      const classes = byFolder.get(folder) ?? new Set<string>()
      for (const cls of field.classes) if (!/^ds-control(--|$)/.test(cls) && cls !== 'ds-indent') classes.add(cls)
      byFolder.set(folder, classes)
    }
    const violations = [...byFolder].flatMap(([folder, classes]) => r1Violations(folder, classes))
    expect(violations).toEqual([])
  })

  it('never writes aria-describedby or aria-invalid on a dsControl: the field or the invalid / describedBy inputs do', () => {
    const offenders = FIELDS.filter(
      (field) => /\bdsControl\b/.test(field.tag) && /aria-(invalid|describedby)/.test(field.tag)
    ).map((field) => `${field.file}: ${field.tag.replace(/\s+/g, ' ').slice(0, 120)}`)
    expect(offenders).toEqual([])
  })

  it('ships the field primitives', () => {
    const source = (file: string): string => read(`libs/design-system/src/${file}`)
    expect(source('lib/components/form-field/form-field-context.ts')).toContain('export const DS_FORM_FIELD')
    expect(source('lib/components/search-field/search-field-context.ts')).toContain('export const DS_SEARCH_FIELD')
    expect(source('index.ts')).toContain("./lib/components/form-field/form-field-context'")
    expect(source('index.ts')).toContain("./lib/components/search-field/search-field.component'")
    expect(source('lib/components/control/control.directive.ts')).toContain(
      "selector: 'input[dsControl], select[dsControl], textarea[dsControl]'"
    )
  })
})
