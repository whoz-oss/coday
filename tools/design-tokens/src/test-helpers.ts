import { Linter } from 'eslint'

const plugin = require('./plugin.cjs')

export const FIXED_INDEX = { tokens: ['--color-text', '--color-primary', '--radius-md'], prefixes: ['--mat-', '--mdc-'] }

/** Lints SCSS text with the plugin; `options` is the rule option (e.g. an injected token index). */
export function lint(code: string, rule: string, options?: unknown): Linter.LintMessage[] {
  const linter = new Linter({ configType: 'flat' })
  const ruleConfig: any = options === undefined ? 'error' : ['error', options]
  return linter.verify(
    code,
    [
      {
        files: ['**/*.scss'],
        plugins: { 'design-tokens': plugin },
        language: 'design-tokens/scss',
        rules: { [`design-tokens/${rule}`]: ruleConfig },
      } as any,
    ],
    { filename: 'fixture.scss' }
  )
}
