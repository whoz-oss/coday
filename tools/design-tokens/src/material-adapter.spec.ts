import * as fs from 'node:fs'
import * as path from 'node:path'

import type { ChildNode, Declaration, Rule } from 'postcss'
import { parse } from 'postcss'
import { compile, Logger } from 'sass'

/**
 * WZ-36922 (DS 05): one Angular Material adapter, shared by the Coday client and the Factory cockpit, emitted once on the
 * root. Checked on the compiled global stylesheets of both apps.
 */
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')
const ADAPTER = 'libs/design-system/src/styles/_material-adapter.scss'

const APPS: Record<string, string> = {
  client: 'apps/client/src/styles.scss',
  'factory-cockpit': 'apps/factory-cockpit/src/styles.scss',
}

/** Material tokens (after the adapter) and the DS contract token each one must carry. */
const ADAPTED_TOKENS: Record<string, string> = {
  '--mat-dialog-container-color': 'var(--color-modal-bg)',
  '--mat-snack-bar-container-color': 'var(--color-surface)',
  '--mat-menu-container-color': 'var(--color-surface)',
  '--mat-form-field-outlined-focus-outline-color': 'var(--color-accent)',
  '--mat-focus-indicator-border-color': 'var(--color-focus-ring)',
}

/** Container of a snackbar: the client declares its glass guard here (DS 06 debt). */
const GLASS_GUARD_SELECTOR = '.mat-mdc-snack-bar-container'

interface DeclaredAt {
  selector: string
  prop: string
  value: string
}

/** Every custom property declaration of the stylesheet, with the (single) selector list of its rule. */
function customProperties(css: string): DeclaredAt[] {
  const found: DeclaredAt[] = []
  parse(css).walkRules((rule: Rule) => {
    rule.each((node: ChildNode) => {
      if (node.type === 'decl' && (node as Declaration).prop.startsWith('--')) {
        found.push({ selector: rule.selector.trim(), prop: node.prop, value: node.value })
      }
    })
  })
  return found
}

/** Every `*.scss` under the directory, node_modules and dist excluded. */
function scssFiles(directory: string): string[] {
  const files: string[] = []
  for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
    if (entry.name === 'node_modules' || entry.name === 'dist') continue
    const full = path.join(directory, entry.name)
    if (entry.isDirectory()) files.push(...scssFiles(full))
    else if (entry.name.endsWith('.scss')) files.push(full)
  }
  return files
}

describe('Angular Material adapter (libs/design-system)', () => {
  jest.setTimeout(60_000)

  describe.each(Object.entries(APPS))('compiled global stylesheet of %s', (app, file) => {
    let css: string
    let declared: DeclaredAt[]
    const isClient = app === 'client'

    beforeAll(() => {
      const result = compile(path.join(REPO_ROOT, file), {
        loadPaths: [
          REPO_ROOT,
          path.join(REPO_ROOT, 'libs'),
          path.join(REPO_ROOT, 'libs/design-system/src'),
          path.join(REPO_ROOT, 'node_modules'),
        ],
        logger: Logger.silent,
      })
      css = result.css
      declared = customProperties(css)
    })

    it('declares --mat-sys-primary once, on html, from the DS accent', () => {
      const primary = declared.filter((declaration) => declaration.prop === '--mat-sys-primary')
      expect(primary).toHaveLength(1)
      expect(primary[0]?.selector).toBe('html')
      expect(primary[0]?.value).toBe('var(--color-accent)')
    })

    it.each(Object.entries(ADAPTED_TOKENS))('declares %s on html, as %s', (prop, value) => {
      // The client alone has a glass guard on the snackbar container (see below): it is not an adapter declaration.
      const rules = declared
        .filter((declaration) => declaration.prop === prop)
        .filter((declaration) => !(isClient && declaration.selector === GLASS_GUARD_SELECTOR))
      expect(rules.length).toBeGreaterThan(0)
      expect(rules.map((declaration) => declaration.selector)).toEqual(rules.map(() => 'html'))
      expect(rules.map((declaration) => declaration.value)).toEqual(rules.map(() => value))
    })

    it('declares the snackbar glass guard on the client only, never in the cockpit', () => {
      const guards = declared.filter(
        (declaration) =>
          declaration.prop === '--mat-snack-bar-container-color' && declaration.selector === GLASS_GUARD_SELECTOR
      )
      if (isClient) {
        expect(guards).toHaveLength(1)
        expect(guards[0]?.value).toBe('transparent')
      } else {
        expect(guards).toHaveLength(0)
      }
    })

    if (isClient) {
      it('keeps the glass background, important, on the snackbar surface', () => {
        const glass: Declaration[] = []
        parse(css).walkRules((rule: Rule) => {
          if (rule.selector.trim() !== '.mat-mdc-snackbar-surface') return
          rule.each((node: ChildNode) => {
            if (node.type === 'decl' && node.prop === 'background') glass.push(node)
          })
        })
        // The rule holds the plain `var(--glass-bg)` and the `!important` one of the animated-gradient-border mixin: the
        // important one is what wins, so at least one must exist, and every important background must be the glass.
        expect(glass.length).toBeGreaterThan(0)
        const important = glass.filter((declaration) => declaration.important)
        expect(important.length).toBeGreaterThan(0)
        expect(important.every((declaration) => declaration.value.startsWith('var(--glass-bg'))).toBe(true)
      })
    }

    it('has no --mdc-* declaration or reference', () => {
      expect(css).not.toContain('--mdc-')
    })

    it('reads the skin font for the Material typography', () => {
      const body = declared.find((declaration) => declaration.prop === '--mat-sys-body-medium-font')
      expect(body?.value).toContain('var(--font-body)')
    })
  })

  describe('sources', () => {
    it('keeps mat.theme( and *-overrides( in the adapter only', () => {
      const offenders = [...scssFiles(path.join(REPO_ROOT, 'apps')), ...scssFiles(path.join(REPO_ROOT, 'libs'))]
        .filter((file) => path.relative(REPO_ROOT, file) !== ADAPTER)
        .filter((file) => /mat\.theme\(|-overrides\(/.test(fs.readFileSync(file, 'utf8')))
        .map((file) => path.relative(REPO_ROOT, file))
      expect(offenders).toEqual([])
    })

    it('has no second Material layer in the cockpit', () => {
      expect(fs.existsSync(path.join(REPO_ROOT, 'apps/factory-cockpit/src/styles/_material.scss'))).toBe(false)
    })
  })
})
