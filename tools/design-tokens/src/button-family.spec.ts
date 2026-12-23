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

const read = (file: string): string => fs.readFileSync(path.join(REPO_ROOT, file), 'utf8')

// ── Allow-list: every button is in the family or exempted with a reason ───────────────────────────────────────────

/** A tag opening, quote-aware so that a `>` inside `(click)="a > b"` does not end it. */
const TAG = (name: string): RegExp => new RegExp(`<${name}\\b(?:[^>"']|"[^"]*"|'[^']*')*>`, 'g')

const IN_FAMILY = /\bdsButton\b|\bdsIconButton\b|\bmat-menu-item\b|\bmatMenuItem\b/

/**
 * The buttons that are NOT text or icon buttons of this family, by class, with the family they belong to. This map is the
 * inventory "after" of the ticket: rows and disclosure toggles, chips and inline links, identity triggers, backdrops and
 * list controls are the business of other families (menus and lists, statuses and tags, panels).
 */
const ROW = 'row or disclosure toggle (menus and lists family)'
const CHIP = 'chip or inline link inside content (statuses and tags family)'
const IDENTITY = 'identity trigger or picker (panels family)'
const BACKDROP = 'backdrop: not a button for the user'
const LIST_CONTROL = 'list control whose geometry is locked by a spec (menus and lists family)'

const EXEMPT: Readonly<Record<string, string>> = {
  // rows and disclosure toggles
  entry: ROW,
  ac: 'clickable card (panels family)',
  ac__name: CHIP,
  'case-chat__hand-body': ROW,
  'case-chat__tool-call-header': ROW,
  'case-chat__tool-group-header': ROW,
  'case-chat__bubble-annotation-quote': CHIP,
  'case-tree-node__select': ROW,
  'case-tree-node__toggle': ROW,
  'case-drawer-compact__badge': ROW,
  'delegation-card__toggle': ROW,
  'exchange-drawer__folder': ROW,
  'exchange-item__main': ROW,
  environment__row: ROW,
  selected: 'file row of the exchange lists (menus and lists family)',
  'namespace-section__toggle': ROW,
  'namespace-section__open': ROW,
  'namespace-section__row': ROW,
  'namespace-sections__sheet-item': 'bottom sheet menu item (menus and lists family)',
  'notification-bell__item': ROW,
  'namespace-menu__item': 'menu item (menus and lists family)',
  'namespace-badges__item': ROW,
  'project-tree__archives-toggle': ROW,
  'project-tree__chevron': ROW,
  'project-tree__item': ROW,
  'ds-disclosure__header': ROW,
  'ds-segmented__option': 'segmented control option (selection controls family)',
  'shell-user-menu__item': 'menu item (menus and lists family)',
  'mobile-drawer__user-menu-item': 'menu item (menus and lists family)',
  block: 'timeline block of the cockpit (row of a chart)',
  'ev-message-button': 'event-log row (menus and lists family)',
  'ev-diagnostic-button': 'event-log row (menus and lists family)',
  // chips and inline links
  'case-chat__header-title': CHIP,
  'case-chat__header-agents': CHIP,
  'case-chat__tool-call-open': CHIP,
  'case-settings__chip': CHIP,
  'recipient-pill': CHIP,
  'exchange-item__git-status': CHIP,
  'folder-nav__crumb': CHIP,
  'annotation-chip__open': CHIP,
  'file-chip__open': CHIP,
  'case-home__parent': CHIP,
  'project-picker__chip': CHIP,
  'project-toolbar__members': CHIP,
  usage__metric: CHIP,
  'message-image__thumb': 'image thumbnail (content)',
  'composer-attachments__thumbnail-btn': 'image thumbnail (content)',
  '${COPY_BUTTON_CLASS}': 'copy button injected in the rendered markdown (content)',
  // identity triggers and pickers
  'case-shell__user-btn': IDENTITY,
  'shell-sidebar__user-btn': IDENTITY,
  'shell-sidebar__user-avatar-btn': IDENTITY,
  'shell-sidebar__compact-ns-btn': IDENTITY,
  'shell-sidebar__ns-trigger': IDENTITY,
  'shell-sidebar__logo': 'brand logo link (panels family)',
  'shell-topbar-mobile__ns-btn': IDENTITY,
  'shell-topbar-mobile__ns-label': IDENTITY,
  'mobile-drawer__avatar-btn': IDENTITY,
  'mobile-drawer__ns-btn': IDENTITY,
  'mobile-drawer__user-btn': IDENTITY,
  'header__user-btn': IDENTITY,
  'header__brand': 'brand logo link (panels family)',
  'header__admin-btn': IDENTITY,
  'user-trigger': IDENTITY,
  // backdrops
  'image-lightbox__backdrop': BACKDROP,
  'namespace-sections__sheet-backdrop': BACKDROP,
  'mobile-drawer__backdrop': BACKDROP,
  'mobile-drawer__user-menu-backdrop': BACKDROP,
  // list controls
  'case-drawer-list__more-btn': LIST_CONTROL,
  'namespace-sections__more': LIST_CONTROL,
  'namespace-menu__more': LIST_CONTROL,
  'namespace-badges__more': LIST_CONTROL,
}

/** Buttons with no class at all, exempted by file. */
const EXEMPT_FILES: Readonly<Record<string, string>> = {
  'apps/factory-cockpit/src/app/features/workflows/workflow-definition-diagram.component.ts':
    'step card of the workflow diagram (row of a chart)',
}

interface ButtonTag {
  file: string
  tag: string
  classes: string[]
  inFamily: boolean
}

function classesOf(tag: string): string[] {
  const classes: string[] = []
  for (const match of tag.matchAll(/(?<![\w\]-])class="([^"]*)"/g)) {
    classes.push(...(match[1] ?? '').split(/\s+/).filter((name) => name && !name.includes('{{')))
  }
  for (const match of tag.matchAll(/\[class\.([\w-]+)\]/g)) classes.push(match[1] ?? '')
  return classes
}

/** Block comments (JSDoc examples such as `<button dsButton>`) are not templates. */
const withoutBlockComments = (text: string): string => text.replace(/\/\*[\s\S]*?\*\//g, '')

function buttonTags(): ButtonTag[] {
  const found: ButtonTag[] = []
  for (const file of SOURCES.filter((source) => !source.endsWith('.scss'))) {
    const text = withoutBlockComments(read(file))
    for (const match of text.matchAll(TAG('button'))) {
      found.push({ file, tag: match[0], classes: classesOf(match[0]), inFamily: IN_FAMILY.test(match[0]) })
    }
    // An anchor is a button for the user when it has a click handler and goes nowhere.
    for (const match of text.matchAll(TAG('a'))) {
      const tag = match[0]
      if (!/\(click\)/.test(tag) || /\b(href|routerLink)\b|\[(attr\.)?(href|routerLink)\]/.test(tag)) continue
      found.push({ file, tag, classes: classesOf(tag), inFamily: IN_FAMILY.test(tag) })
    }
  }
  return found
}

const BUTTONS = buttonTags()

// ── R1: a class kept on a dsButton / dsIconButton is a hook or a layout rule, never a look ─────────────────────────

const R1_ALLOWED = [
  /^flex(-.*)?$/,
  /^(align-self|justify-self|order|position|inset(-.*)?|top|right|bottom|left|z-index|white-space|text-align)$/,
  /^justify-content$/,
  /^gap$/,
  /^margin(-.*)?$/,
  /^grid-.*$/,
  /^--ds-icon-button-(icon-)?size$/,
]

/** The only look kept on a button, with its reason. */
const R1_EXCEPTIONS: Readonly<Record<string, { properties: string[]; reason: string }>> = {
  'message-annotator__button': {
    properties: ['background', 'box-shadow'],
    reason: 'the button floats over text, it needs its own surface',
  },
  'namespace-section__new': {
    properties: ['opacity', 'transition'],
    reason: 'revealed on hover and focus of the header but kept in the Tab order (transparent, not removed)',
  },
  cta: {
    properties: ['border-color', 'background', 'color'],
    reason: 'the call to action of a run card takes the tone of the run status (--tone)',
  },
  'namespace-section__new--mobile': {
    properties: ['opacity'],
    reason: 'no hover on a phone: always visible',
  },
}

const GLYPH = /^(\.material-symbols-outlined|\.mat-icon|mat-icon|svg)$/

function isAllowedDeclaration(cls: string, prop: string, value: string): boolean {
  const v = value.trim()
  if (R1_ALLOWED.some((pattern) => pattern.test(prop))) return true
  if (prop === 'width' && v === '100%') return true
  // Lifting a constraint (a wrapping label) or hiding the button on a breakpoint is layout, not a look.
  if (prop === 'height' && v === 'auto') return true
  if (/^(min|max)-(width|height)$/.test(prop) && /^(0|none|100%)$/.test(v)) return true
  if (prop === 'display' && v === 'none') return true
  if (prop === 'transform' && /^translate[XY]?\(/.test(v)) return true // centring of an absolutely placed button
  return R1_EXCEPTIONS[cls]?.properties.includes(prop) ?? false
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
      own.map((selector: string) => (selector.includes('&') ? selector.replace(/&/g, parent) : `${parent} ${selector}`.trim()))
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
          const hasClass = new RegExp(`\\.${cls}(?![\\w-])`).test(selector)
          if (!hasClass) continue
          const onButton = new RegExp(`\\.${cls}(?![\\w-])`).test(subject)
          if (!onButton && !GLYPH.test(subject.replace(/:.*$/, ''))) continue
          rule.each((child: any) => {
            if (child.type !== 'decl') return
            if (!isAllowedDeclaration(cls, child.prop, child.value)) {
              violations.push(`${file}:${child.source?.start?.line} .${cls} sets \`${child.prop}\``)
            }
          })
        }
      }
    })
  }
  return [...new Set(violations)]
}

describe('one text button and one icon button, no local copy', () => {
  it('scans the sources of apps/ and libs/', () => {
    expect(SOURCES.length).toBeGreaterThan(100)
  })

  it.each(FORBIDDEN)('leaves $name nowhere in apps/ and libs/', ({ pattern }) => {
    const offenders = SOURCES.filter((file) => pattern.test(fs.readFileSync(path.join(REPO_ROOT, file), 'utf8')))
    expect(offenders).toEqual([])
  })

  it('finds the buttons of the templates', () => {
    expect(BUTTONS.length).toBeGreaterThan(100)
    expect(BUTTONS.filter((button) => button.inFamily).length).toBeGreaterThan(100)
  })

  it('has a reason for every exemption', () => {
    for (const [key, reason] of [...Object.entries(EXEMPT), ...Object.entries(EXEMPT_FILES)]) {
      expect({ key, reason: reason.trim() }).not.toEqual({ key, reason: '' })
    }
  })

  it('has every button on dsButton, dsIconButton or a menu item, or exempted by class', () => {
    const offenders = BUTTONS.filter(
      (button) =>
        !button.inFamily &&
        EXEMPT_FILES[button.file] === undefined &&
        !button.classes.some((cls) => EXEMPT[cls] !== undefined)
    ).map((button) => `${button.file}: ${button.classes.join(' ') || '(no class)'}`)
    expect([...new Set(offenders)]).toEqual([])
  })

  it('keeps on a dsButton / dsIconButton class a hook or a layout rule, never a look (R1)', () => {
    const byFolder = new Map<string, Set<string>>()
    for (const button of BUTTONS.filter((candidate) => candidate.inFamily && /dsButton|dsIconButton/.test(candidate.tag))) {
      const folder = button.file.slice(0, button.file.lastIndexOf('/'))
      const classes = byFolder.get(folder) ?? new Set<string>()
      for (const cls of button.classes) if (!/^ds-(button|icon-button)\b/.test(cls)) classes.add(cls)
      byFolder.set(folder, classes)
    }
    const violations = [...byFolder].flatMap(([folder, classes]) => r1Violations(folder, classes))
    expect(violations).toEqual([])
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
