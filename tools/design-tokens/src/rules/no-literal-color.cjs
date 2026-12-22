'use strict'

const { colorLiterals, namedColorsApplyTo } = require('../color.cjs')
const { parseValue } = require('../value.cjs')

/** Literal colours (hex, colour functions without var(), named colours) in a declaration value. */
module.exports = {
  meta: {
    type: 'problem',
    docs: { description: 'Disallow literal colours in component styles: use a design token (`var(--color-*)`).' },
    schema: [],
    messages: {
      literalColor: 'Literal colour `{{color}}`: use a design token (`var(--color-*)`) instead.',
    },
  },
  create(context) {
    return {
      decl(node) {
        // SCSS variables are compile-time values, out of scope.
        if (node.prop.startsWith('$')) return
        const nodes = parseValue(node.value)
        for (const color of colorLiterals(nodes, { checkNamed: namedColorsApplyTo(node.prop) })) {
          context.report({ node, messageId: 'literalColor', data: { color } })
        }
      },
    }
  },
}
