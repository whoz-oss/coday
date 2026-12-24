import * as fs from 'node:fs'
import * as path from 'node:path'

/**
 * WZ-36929 (DS 13): the menus of AgentOS and the Factory cockpit are drawn by one menu look and one menu behaviour, whatever
 * the engine: the Material menus (`mat-menu`) through the shared `.ds-menu-panel`, the in-place menus through
 * `dsMenu` / `dsMenuItem` / `dsMenuSeparator`. The read-only label / value pairs are `dsDefinitionList`. No local
 * presentation copy is left in `apps/` and `libs/`. The composer listboxes are `ds-option-list` (WZ-36976), the namespace
 * picker is a `dsPopover` holding `dsListButton` rows, and the participant rows are `ds-member-row`: no remainder is frozen
 * any more. `apps/desktop` (Electron static pages) is out of this family.
 */
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')

const SKIPPED_DIRS = new Set(['node_modules', 'dist', '.angular', '.nx', 'coverage', 'desktop'])
const SCANNED_EXTENSIONS = new Set(['.html', '.ts', '.scss'])
const PRIMITIVES_DIR = 'libs/design-system/src/lib/components/'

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

/** A tag opening, quote-aware so that a `>` inside `(click)="a > b"` does not end it. */
const TAG = (name: string): RegExp => new RegExp(`<${name}(?![\\w-])(?:[^>"']|"[^"]*"|'[^']*')*>`, 'g')
const ANY_TAG = /<[a-zA-Z][\w-]*(?:[^>"']|"[^"]*"|'[^']*')*>/g

const isPrimitive = (file: string): boolean => file.startsWith(PRIMITIVES_DIR)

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

describe('one menu look and one menu behaviour, no local copy', () => {
  it('scans the sources of apps/ and libs/', () => {
    expect(SOURCES.length).toBeGreaterThan(100)
  })

  // ── 1-3: roles are not mixed, every Material menu wears the shared panel ──

  it('has no hand-written role="menu" outside the design system primitives', () => {
    const offenders = SOURCES.filter((file) => !isPrimitive(file) && /\brole="menu"/.test(read(file)))
    expect(offenders).toEqual([])
  })

  it('has a menuitem role only on a Material menu item', () => {
    const offenders: string[] = []
    for (const file of SOURCES.filter((source) => !source.endsWith('.scss') && !isPrimitive(source))) {
      const text = read(file)
      if (!text.includes('role="menuitem')) continue
      for (const match of text.matchAll(ANY_TAG)) {
        if (/\brole="menuitem/.test(match[0]) && !/\bmat-menu-item\b/.test(match[0])) offenders.push(file)
      }
    }
    expect([...new Set(offenders)]).toEqual([])
  })

  it('puts ds-menu-panel on every mat-menu', () => {
    const offenders: string[] = []
    for (const file of SOURCES.filter((source) => !source.endsWith('.scss'))) {
      for (const match of read(file).matchAll(TAG('mat-menu'))) {
        if (!classesOf(match[0]).includes('ds-menu-panel')) offenders.push(`${file}: ${match[0]}`)
      }
    }
    expect(offenders).toEqual([])
  })

  // ── 4: the removed copies stay removed ──

  const REMOVED: ReadonlyArray<{ name: string; pattern: RegExp }> = [
    { name: 'the client-only kebab panel class', pattern: /ds-kebab-panel/ },
    { name: 'the cockpit sf-menu-danger', pattern: /sf-menu-danger/ },
    { name: 'the cockpit sf-user-menu__label / __check', pattern: /sf-user-menu__(label|check)/ },
    { name: 'the hand-made shell user menu item', pattern: /shell-user-menu__item/ },
    { name: 'the hand-made shell user menu separator', pattern: /shell-user-menu__separator/ },
    {
      name: 'the copied mobile drawer user menu look',
      pattern: /mobile-drawer__user-menu-(item|sep|hint|section)/,
    },
    { name: 'the config change card local dl', pattern: /config-change__fields/ },
    { name: 'the removed menu mixins', pattern: /ds\.menu-item|ds\.menu-separator|text-menu-item/ },
    { name: 'the history table local empty row', pattern: /class="mat-cell empty"/ },
    {
      name: 'the composer listbox copies',
      pattern:
        /(agent|file|prompt)-autocomplete__(item|group-label|description)|agent-autocomplete__name|prompt-autocomplete__param|--autocomplete-(max-height|item-min-height)/,
    },
    {
      name: 'the member row copies',
      pattern:
        /case-members__(member-(info|name|email|role|remove)|avatar|agent-avatar|you|agent-warning)|project-members__(avatar|info|name|email|you|role|remove)|--participant-hue/,
    },
    {
      name: 'the namespace picker copies',
      pattern: /namespace-menu__(separator|item-name|item-hint|item--active|config-icon)|shell-sidebar__ns-item-check/,
    },
  ]

  it.each(REMOVED)('leaves $name nowhere in apps/ and libs/', ({ pattern }) => {
    expect(SOURCES.filter((file) => pattern.test(read(file)))).toEqual([])
  })

  // ── 5: a listbox is ds-option-list, nowhere else (WZ-36976) ──

  /** A tag that carries the role (a CSS selector string such as `[role="listbox"]` is not a tag). */
  const LISTBOX_TAG = /<\w[^<>]*\brole="listbox"/
  const OPTION_TAG = /<\w[^<>]*\brole="option"/

  const filesWith = (tag: RegExp): string[] =>
    SOURCES.filter((file) => !file.endsWith('.scss') && !isPrimitive(file) && tag.test(read(file)))

  it('has a listbox only in ds-option-list', () => {
    expect(filesWith(LISTBOX_TAG)).toEqual([])
  })

  it('has an option role only in ds-option-list', () => {
    expect(filesWith(OPTION_TAG)).toEqual([])
  })

  it('renders the namespace menu inside a dsPopover, in the four hosts', () => {
    const OPENING = /<agentos-namespace-menu/g
    const INSIDE_POPOVER =
      /<div\s(?:[^>"']|"[^"]*"|'[^']*')*\bdsPopover\b(?:[^>"']|"[^"]*"|'[^']*')*>\s*<agentos-namespace-menu/g
    let total = 0
    const offenders: string[] = []
    for (const file of SOURCES.filter((source) => source.endsWith('.html'))) {
      const text = read(file)
      const opened = (text.match(OPENING) ?? []).length
      if (opened === 0) continue
      total += opened
      if ((text.match(INSIDE_POPOVER) ?? []).length !== opened) offenders.push(file)
    }
    expect(offenders).toEqual([])
    expect(total).toBe(4)
  })

  // ── 6: a definition list is dsDefinitionList, or exempted with a reason ──

  const EXEMPT_DL: Readonly<Record<string, string>> = {
    'libs/agentos-ui/src/lib/components/case-chat/case-chat.component.html':
      'usage readout strip of a chat turn (horizontal, not a label / value grid)',
  }

  const handMadeDlFiles = (): string[] =>
    SOURCES.filter(
      (file) =>
        !file.endsWith('.scss') &&
        [...read(file).matchAll(TAG('dl'))].some((match) => !/\bdsDefinitionList\b/.test(match[0]))
    )

  it('has every dl on dsDefinitionList, or exempted with a reason', () => {
    expect(handMadeDlFiles().filter((file) => EXEMPT_DL[file] === undefined)).toEqual([])
  })

  it('has no stale entry in the exempted dl list', () => {
    const found = new Set(handMadeDlFiles())
    expect(Object.keys(EXEMPT_DL).filter((file) => !found.has(file))).toEqual([])
  })

  // ── 7: a class kept on a dsMenu, a dsPopover or a dsListButton is a hook or a layout rule, never a look ──

  const LOOK = /^(background|border|box-shadow|padding|color|font)/
  const SURFACE_MARKER = /\s(?:dsMenu|dsPopover|dsListButton)(?![\w-])/

  it('keeps on a dsMenu, dsPopover or dsListButton class a layout rule only, never a look', () => {
    const postcssScss = require('postcss-scss')
    const byFolder = new Map<string, Set<string>>()
    for (const file of SOURCES.filter((source) => !source.endsWith('.scss'))) {
      const text = read(file)
      if (!/dsMenu|dsPopover|dsListButton/.test(text)) continue
      for (const match of text.matchAll(ANY_TAG)) {
        if (!SURFACE_MARKER.test(match[0])) continue
        const folder = file.slice(0, file.lastIndexOf('/'))
        const classes = byFolder.get(folder) ?? new Set<string>()
        for (const cls of classesOf(match[0])) classes.add(cls)
        byFolder.set(folder, classes)
      }
    }
    expect(byFolder.size).toBeGreaterThan(0)

    const violations: string[] = []
    for (const [folder, classes] of byFolder) {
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

  // ── 8: the three primitives exist ──

  it('ships the menu, popover and list button directives', () => {
    const directive = (file: string): string =>
      fs.readFileSync(path.join(REPO_ROOT, 'libs/design-system/src/lib/components', file), 'utf8')
    expect(directive('menu/menu.directive.ts')).toContain("selector: '[dsMenu]'")
    expect(directive('menu/menu-item.directive.ts')).toContain("selector: 'button[dsMenuItem], a[dsMenuItem]'")
    expect(directive('menu/menu-separator.directive.ts')).toContain("selector: '[dsMenuSeparator]'")
    expect(directive('popover/popover.directive.ts')).toContain("selector: '[dsPopover]'")
    expect(directive('list-button/list-button.directive.ts')).toContain(
      "selector: 'button[dsListButton], a[dsListButton]'"
    )
  })

  // ── 9: the danger label colour reaches a Material item (compiled CSS of both apps) ──
  //
  // Material colours the label from `--mat-menu-item-label-text-color` in a (0,1,0) rule. A `color` written on
  // `.ds-menu-panel .mat-mdc-menu-item` (0,2,0) would beat it, and the danger variant, which only sets the token,
  // would lose its red label.

  describe.each([
    ['client', 'apps/client/src/styles.scss'],
    ['factory-cockpit', 'apps/factory-cockpit/src/styles.scss'],
  ])('compiled global stylesheet of %s', (_app, file) => {
    jest.setTimeout(60_000)

    let rules: Array<{ selectors: string[]; decls: Array<{ prop: string; value: string }> }>

    beforeAll(() => {
      const { compile, Logger } = require('sass')
      const { parse } = require('postcss')
      const css: string = compile(path.join(REPO_ROOT, file), {
        loadPaths: [
          REPO_ROOT,
          path.join(REPO_ROOT, 'libs'),
          path.join(REPO_ROOT, 'libs/design-system/src'),
          path.join(REPO_ROOT, 'node_modules'),
        ],
        logger: Logger.silent,
      }).css
      rules = []
      parse(css).walkRules((rule: any) => {
        const decls: Array<{ prop: string; value: string }> = []
        rule.each((child: any) => {
          if (child.type === 'decl') decls.push({ prop: child.prop, value: child.value })
        })
        rules.push({
          selectors: String(rule.selector)
            .split(',')
            .map((s) => s.trim().replace(/["']/g, '')),
          decls,
        })
      })
    })

    /** The rules of the Material panel whose subject (last compound selector) is a Material menu item. */
    const itemRules = () =>
      rules.filter((rule) =>
        rule.selectors.some((selector) => {
          if (!selector.includes('.ds-menu-panel')) return false
          const subject = selector.split(/[\s>+~]+/).pop() ?? ''
          return /\.mat-mdc-menu-item(?![\w-])/.test(subject)
        })
      )

    it('writes no color on a .ds-menu-panel Material item: the label takes it from the Material token', () => {
      expect(itemRules().length).toBeGreaterThan(0)
      const offenders = itemRules().flatMap((rule) =>
        rule.decls.filter((decl) => decl.prop === 'color').map(() => rule.selectors.join(', '))
      )
      expect(offenders).toEqual([])
    })

    it('sets the danger label colour through the Material token, on the danger item', () => {
      const danger = itemRules().filter((rule) => rule.selectors.some((s) => s.endsWith('[data-variant=danger]')))
      expect(danger.flatMap((rule) => rule.decls)).toContainEqual({
        prop: '--mat-menu-item-label-text-color',
        value: 'var(--color-error)',
      })
    })
  })
})
