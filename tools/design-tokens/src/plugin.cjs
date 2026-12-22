'use strict'

const { scss } = require('./scss-language.cjs')

module.exports = {
  meta: { name: 'design-tokens', version: '1.0.0' },
  languages: { scss },
  rules: {
    'no-literal-color': require('./rules/no-literal-color.cjs'),
    'no-color-fallback': require('./rules/no-color-fallback.cjs'),
    'no-undefined-token': require('./rules/no-undefined-token.cjs'),
  },
}
