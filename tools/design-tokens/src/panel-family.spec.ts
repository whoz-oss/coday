import * as fs from 'node:fs'
import * as path from 'node:path'

/**
 * WZ-36930 (DS 14): the panels, cards and sections of AgentOS and the Factory cockpit are drawn by the `ds-*` primitives of
 * the family: `ds-drawer` (the engine: persistent on a wide viewport, modal on a narrow one), `ds-side-panel` (the frame),
 * `ds-panel-section`, `ds-card` and `dsSurface` (the box of a block of a page), `ds-section-header`, `ds-group`,
 * `ds-disclosure`. The cockpit copies (`.sf-panel`, `.sf-overline`) and the dead drawer binding are gone, the seven
 * components of the family have no colour fallback left, and the remainder is migrated (WZ-36979): the two hand-made modal
 * panels are `ds-modal-panel`, the muted blocks, run card and item cards are `dsSurface` (muted / interactive / edge), the
 * panel headers `dsSurfaceHeader`. What is not a panel (popovers, triggers, message content) is exempted with a reason.
 * `apps/desktop` (Electron static pages) is out of this family.
 */
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')

const SKIPPED_DIRS = new Set(['node_modules', 'dist', '.angular', '.nx', 'coverage', 'desktop'])
const SCANNED_EXTENSIONS = new Set(['.html', '.ts', '.scss'])
const DS_SRC = 'libs/design-system/src/'
const COMPONENTS_DIR = `${DS_SRC}lib/components/`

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

/** Block, HTML and line comments are documentation (JSDoc examples, "was" notes), not markup. */
const stripComments = (text: string): string =>
  text
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/<!--[\s\S]*?-->/g, '')
    .replace(/(^|\s)\/\/.*$/gm, '$1')

const read = (file: string): string => stripComments(fs.readFileSync(path.join(REPO_ROOT, file), 'utf8'))

const ANY_TAG = /<[a-zA-Z][\w-]*(?:[^>"']|"[^"]*"|'[^']*')*>/g

function classesOf(tag: string): string[] {
  const classes: string[] = []
  for (const match of tag.matchAll(/(?<![\w\]-])class="([^"]*)"/g)) {
    classes.push(...(match[1] ?? '').split(/\s+/).filter((name) => name && !name.includes('{{')))
  }
  for (const match of tag.matchAll(/\[class\.([\w-]+)\]/g)) classes.push(match[1] ?? '')
  return classes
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

describe('one surface, one drawer engine, no local copy', () => {
  const postcssScss = require('postcss-scss')

  it('scans the sources of apps/ and libs/', () => {
    expect(SOURCES.length).toBeGreaterThan(100)
  })

  // ── 1: the removed copies stay removed ──

  const REMOVED: ReadonlyArray<{ name: string; pattern: RegExp }> = [
    { name: 'the cockpit sf-panel', pattern: /sf-panel/ },
    { name: 'the cockpit sf-overline', pattern: /sf-overline/ },
    { name: 'the dead drawer overlay class', pattern: /ds-drawer__sidenav--overlay/ },
    { name: 'the hand-made mobile drawer overlay', pattern: /mobile-drawer__overlay/ },
    { name: 'the hand-made mobile drawer backdrop', pattern: /mobile-drawer__backdrop/ },
    { name: 'the hand-made namespace sheet backdrop', pattern: /namespace-sections__sheet-backdrop/ },
    { name: 'the cockpit user menu identity classes', pattern: /sf-user-menu__/ },
    { name: 'the cockpit spinner class', pattern: /\bsf-spin\b/ },
    { name: 'the Material card in the cockpit', pattern: /<mat-card\b/ },
  ]

  it.each(REMOVED)('leaves $name nowhere in apps/ and libs/', ({ pattern }) => {
    expect(SOURCES.filter((file) => pattern.test(read(file)))).toEqual([])
  })

  it('sets the sidenav scrim colour only in the Material adapter', () => {
    const owner = `${DS_SRC}styles/_material-adapter.scss`
    expect(SOURCES.filter((file) => file !== owner && read(file).includes('--mat-sidenav-scrim-color'))).toEqual([])
  })

  // ── 2: the seven components of the family have no colour fallback ──

  const FAMILY = ['card', 'drawer', 'side-panel', 'panel-section', 'section-header', 'group', 'disclosure']

  it.each(FAMILY)('has no colour fallback in the stylesheet of %s', (name) => {
    const files = SOURCES.filter((file) => file.startsWith(`${COMPONENTS_DIR}${name}/`) && file.endsWith('.scss'))
    expect(files.length).toBeGreaterThan(0)
    const offenders = files.filter((file) => /var\(--color-[\w-]+\s*,/.test(read(file)))
    expect(offenders).toEqual([])
  })

  // ── 3: a hand-made surface (divider border + medium radius in one rule or one mixin body) is the primitive, or exempted ──

  const POPOVER = 'floating popover or picker surface (shadow-lg): menus and popovers family (dsPopover, WZ-36976)'
  const TRIGGER = 'bordered trigger button: buttons family (IDENTITY exemption of button-family.spec.ts)'
  const CONTENT = 'content of a message or a document (trace, diff, thumbnail, chip, notice), not a panel'
  const AGENTOS = 'libs/agentos-ui/src/lib/components'

  /** Surfaces that are not this family, each with its reason. */
  const EXEMPT_SURFACE: Readonly<Record<string, string>> = {
    'apps/client/src/app/welcome/steps/folder-step.component.scss':
      'the folder browser of the onboarding: a page widget of the Welcome flow (DS 06)',
    'apps/client/src/app/welcome/steps/providers-step.component.scss':
      'the provider choice cards of the onboarding: page cards of the Welcome flow (DS 06)',
    [`${AGENTOS}/case-chat/case-chat.component.scss`]: CONTENT,
    [`${AGENTOS}/case-home/case-home.component.scss`]: POPOVER,
    [`${AGENTOS}/case-settings/case-settings.component.scss`]: POPOVER,
    [`${AGENTOS}/case-shell/case-shell.component.scss`]: TRIGGER,
    [`${AGENTOS}/case-shell/shell-sidebar/shell-sidebar.component.scss`]: TRIGGER,
    [`${AGENTOS}/case-shell/shell-topbar-mobile/shell-topbar-mobile.component.scss`]: TRIGGER,
    [`${AGENTOS}/case-shell/shell-case-switcher-mobile/shell-case-switcher-mobile.component.scss`]:
      'bordered trigger buttons and the namespace menu popover of the mobile drawer: buttons and menus families (dsPopover, WZ-36976)',
    [`${AGENTOS}/case-usage/case-usage.component.scss`]: POPOVER,
    [`${AGENTOS}/composer-project-picker/composer-project-picker.component.scss`]: POPOVER,
    [`${AGENTOS}/exchange-content-viewer/exchange-content-viewer.component.scss`]: CONTENT,
    [`${AGENTOS}/file-chip/_file-chip-styles.scss`]: CONTENT,
    [`${AGENTOS}/message-annotator/message-annotator.component.scss`]: CONTENT,
    [`${AGENTOS}/message-image/message-image.component.scss`]: CONTENT,
    [`${AGENTOS}/notification-bell/notification-bell.component.scss`]: POPOVER,
    [`${AGENTOS}/selection-composer/selection-composer.component.scss`]: POPOVER,
  }

  const BORDER_PROP = /^border(-top|-right|-bottom|-left)?(-color)?$/
  const DIVIDER = /var\(--color-(divider|border)(?![\w-])/
  const MEDIUM_RADIUS = /var\(--radius-md(?![\w-])/

  /** The SCSS files outside the design system that declare, in one rule or one mixin body, a divider border and the medium radius. */
  const isSurfaceBlock = (node: any): boolean => {
    let border = false
    let radius = false
    node.each((child: any) => {
      if (child.type !== 'decl') return
      if (BORDER_PROP.test(child.prop) && DIVIDER.test(child.value)) border = true
      if (child.prop === 'border-radius' && MEDIUM_RADIUS.test(child.value)) radius = true
    })
    return border && radius
  }

  const handMadeSurfaceFiles = (): string[] =>
    SOURCES.filter((file) => file.endsWith('.scss') && !file.startsWith(DS_SRC)).filter((file) => {
      let found = false
      const root = postcssScss.parse(read(file))
      root.walkRules((rule: any) => {
        if (isSurfaceBlock(rule)) found = true
      })
      // A mixin is an at-rule: its body declares the look of every element that includes it.
      root.walkAtRules('mixin', (atRule: any) => {
        if (isSurfaceBlock(atRule)) found = true
      })
      return found
    })

  it('draws a surface (divider border + medium radius) only through the primitive, or in an exempted file', () => {
    const offenders = handMadeSurfaceFiles().filter((file) => EXEMPT_SURFACE[file] === undefined)
    expect(offenders).toEqual([])
  })

  it('has no stale entry in the exempted surface list', () => {
    const found = new Set(handMadeSurfaceFiles())
    expect(Object.keys(EXEMPT_SURFACE).filter((file) => !found.has(file))).toEqual([])
  })

  // ── 4: a class kept on a dsSurface / dsSurfaceHeader element is a layout rule, never a look ──

  const LOOK = /^(background|border|box-shadow)/
  const SURFACE_ATTRIBUTE = /\sdsSurface(Header)?(?=[\s=>])/

  it('keeps on a dsSurface or dsSurfaceHeader class a layout rule only, never a look', () => {
    const byFolder = new Map<string, Set<string>>()
    const tagsByFolder = new Map<string, Set<string>>()
    for (const file of SOURCES.filter((source) => !source.endsWith('.scss'))) {
      const text = read(file)
      if (!text.includes('dsSurface')) continue
      for (const match of text.matchAll(ANY_TAG)) {
        if (!SURFACE_ATTRIBUTE.test(match[0])) continue
        const folder = file.slice(0, file.lastIndexOf('/'))
        const classes = byFolder.get(folder) ?? new Set<string>()
        for (const cls of classesOf(match[0])) classes.add(cls)
        byFolder.set(folder, classes)
        const tags = tagsByFolder.get(folder) ?? new Set<string>()
        tags.add(/^<([a-zA-Z][\w-]*)/.exec(match[0])?.[1] ?? '')
        tagsByFolder.set(folder, tags)
      }
    }
    expect(byFolder.size).toBeGreaterThan(0)

    const violations: string[] = []
    for (const [folder, classes] of byFolder) {
      const tags = tagsByFolder.get(folder) ?? new Set<string>()
      const scssFiles = fs
        .readdirSync(path.join(REPO_ROOT, folder))
        .filter((name) => name.endsWith('.scss'))
        .map((name) => `${folder}/${name}`)
      for (const file of scssFiles) {
        postcssScss.parse(read(file)).walkRules((rule: any) => {
          for (const selector of resolvedSelectors(rule)) {
            const subject = selector.split(/[\s>+~]+/).pop() ?? ''
            // A bare type selector (`fieldset { border: 0 }`) is more specific than `.ds-surface` and defeats it.
            // `fieldset:not(.ds-surface)` is not bare: it leaves the surfaces alone.
            if (tags.has(subject)) {
              rule.each((child: any) => {
                if (child.type === 'decl' && LOOK.test(child.prop)) {
                  violations.push(`${file}:${child.source?.start?.line} ${subject} reset beats dsSurface`)
                }
              })
            }
            for (const cls of classes) {
              if (!new RegExp(`\\.${cls}(?![\\w-])`).test(subject)) continue
              rule.each((child: any) => {
                if (child.type === 'decl' && LOOK.test(child.prop)) {
                  violations.push(`${file}:${child.source?.start?.line} .${cls} sets \`${child.prop}\``)
                }
              })
            }
          }
        })
      }
    }
    expect([...new Set(violations)]).toEqual([])
  })

  // ── 5: the primitive exists, and ds-card wears it ──

  const component = (file: string): string => fs.readFileSync(path.join(REPO_ROOT, COMPONENTS_DIR, file), 'utf8')

  it('ships the dsSurface directive and puts its class on the ds-card host', () => {
    expect(component('surface/surface.directive.ts')).toContain("selector: '[dsSurface]'")
    expect(component('card/card.component.ts')).toContain("'ds-surface'")
  })

  it('ships the dsSurfaceHeader directive and the ds-modal-panel component', () => {
    expect(component('surface/surface-header.directive.ts')).toContain("selector: '[dsSurfaceHeader]'")
    expect(component('modal-panel/modal-panel.component.ts')).toContain("selector: 'ds-modal-panel'")
  })

  // ── 6: a frame is never modal; only the engine decides ──

  it.each(['side-panel/side-panel.component.ts', 'panel-section/panel-section.component.ts'])(
    'gives no dialog role, aria-modal or focus trap to the frame %s',
    (file) => {
      const text = stripComments(component(file))
      for (const forbidden of ['aria-modal', "role: 'dialog'", 'role="dialog"', 'cdkTrapFocus', 'FocusTrap']) {
        expect(text).not.toContain(forbidden)
      }
    }
  )
})
