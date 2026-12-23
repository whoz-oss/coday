import * as fs from 'node:fs'
import * as os from 'node:os'
import * as path from 'node:path'

const { declaredTokens, boundTokens, buildTokenIndex, isDefined } = require('./token-index.cjs')

describe('token index', () => {
  it('reads custom property declarations from SCSS', () => {
    const tokens = declaredTokens(':root { --a: 1; --b-c:2 } .x { --d : 3; color: var(--e); }')
    expect([...tokens].sort()).toEqual(['--a', '--b-c', '--d'])
  })

  it('does not count a var() usage as a declaration', () => {
    expect(declaredTokens('a { color: var(--used, red); }').size).toBe(0)
  })

  it('reads [style.--x] bindings', () => {
    const html = '<li [style.--presence-hue]="p.hue" [style.width.px]="3"></li><div [style.--depth]="depth"></div>'
    expect([...boundTokens(html)].sort()).toEqual(['--depth', '--presence-hue'])
  })

  describe('from a repository on disk', () => {
    let root: string

    beforeAll(() => {
      root = fs.mkdtempSync(path.join(os.tmpdir(), 'design-tokens-'))
      const write = (file: string, content: string) => {
        fs.mkdirSync(path.dirname(path.join(root, file)), { recursive: true })
        fs.writeFileSync(path.join(root, file), content)
      }
      write('apps/client/src/colors.scss', ':root { --color-text: #111; }')
      write('libs/ui/src/card.scss', '.card { --card-gap: 4px; }')
      write('libs/ui/src/card.html', '<div [style.--card-hue]="hue"></div>')
      write('libs/ui/src/card.ts', 'template: \'<i [style.--ts-bound]="x"></i>\'')
      write('libs/ui/node_modules/dep/ignored.scss', ':root { --ignored: 1; }')
      write('libs/ui/dist/ignored.scss', ':root { --also-ignored: 1; }')
    })

    afterAll(() => fs.rmSync(root, { recursive: true, force: true }))

    it('collects declarations and bindings, and skips node_modules and dist', () => {
      const index = buildTokenIndex(root)
      expect([...index.tokens].sort()).toEqual(['--card-gap', '--card-hue', '--color-text', '--ts-bound'])
    })

    it('loads the documented third-party prefixes', () => {
      const index = buildTokenIndex(root)
      expect(index.prefixes).toEqual(['--mat-'])
      expect(index.prefixes).not.toContain('--mdc-')
    })

    it('answers isDefined from tokens, extra tokens and prefixes', () => {
      const index = buildTokenIndex(root)
      expect(isDefined(index, '--color-text')).toBe(true)
      expect(isDefined(index, '--mat-foo')).toBe(true)
      expect(isDefined(index, '--shadow-md')).toBe(false)
      expect(isDefined(index, '--local', new Set(['--local']))).toBe(true)
    })
  })

  it('has a real repository index that knows the token sources and the Material contract', () => {
    const index = buildTokenIndex(path.resolve(__dirname, '..', '..', '..'))
    expect(index.tokens.has('--color-text')).toBe(true)
    expect(index.tokens.has('--presence-hue')).toBe(true)
    expect(isDefined(index, '--mat-icon-button-icon-size')).toBe(true)
  })
})
