// Design-token guardrails: lints the SCSS of apps/ and libs/ (see tools/design-tokens/README.md).
// Separate from eslint.config.js on purpose: the existing `lint` targets are not affected by these rules.
import plugin from './tools/design-tokens/src/plugin.cjs'

const RULES = {
  'design-tokens/no-literal-color': 'error',
  'design-tokens/no-color-fallback': 'error',
  'design-tokens/no-undefined-token': 'error',
}

export default [
  { ignores: ['**/dist/**', '**/node_modules/**'] },
  {
    files: ['apps/**/*.scss', 'libs/**/*.scss'],
    plugins: { 'design-tokens': plugin },
    language: 'design-tokens/scss',
    linterOptions: { reportUnusedDisableDirectives: 'off' },
    rules: RULES,
  },
  {
    // The ONLY exemption: the token sources define the palette, so they hold literal colours by design
    // (rules no-literal-color and no-color-fallback). no-undefined-token still applies to them.
    // typography.scss has no colour today; it is listed because it is a token source too.
    files: ['apps/client/src/app/styles/colors.scss', 'apps/client/src/app/styles/typography.scss'],
    rules: {
      'design-tokens/no-literal-color': 'off',
      'design-tokens/no-color-fallback': 'off',
    },
  },
]
