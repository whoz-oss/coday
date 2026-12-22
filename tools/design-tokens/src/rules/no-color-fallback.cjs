'use strict'

const { colorLiterals, namedColorsApplyTo } = require('../color.cjs')
const { parseValue, findVarCalls, splitVarCall } = require('../value.cjs')

/** `var(--x, <colour>)`: the fallback hides a missing token and duplicates the palette. Non-colour fallbacks are fine. */
module.exports = {
  meta: {
    type: 'problem',
    docs: { description: 'Disallow a colour as the fallback of var(): define the token instead.' },
    schema: [],
    messages: {
      colorFallback:
        'Colour fallback `{{color}}` in `var({{token}}, ...)`: define the token instead of hiding it behind a fallback.',
    },
  },
  create(context) {
    return {
      decl(node) {
        if (node.prop.startsWith('$')) return
        const checkNamed = namedColorsApplyTo(node.prop)
        for (const call of findVarCalls(parseValue(node.value))) {
          const { tokenName, fallback } = splitVarCall(call)
          if (!fallback) continue
          for (const color of colorLiterals(fallback, { checkNamed })) {
            context.report({
              node,
              messageId: 'colorFallback',
              data: { color, token: tokenName ?? '...' },
            })
          }
        }
      },
    }
  },
}
