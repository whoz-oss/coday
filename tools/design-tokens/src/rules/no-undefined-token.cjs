'use strict'

const { getDefaultTokenIndex, declaredTokens, isDefined } = require('../token-index.cjs')
const { parseValue, findVarCalls, splitVarCall } = require('../value.cjs')

/**
 * `var(--x)` where `--x` is defined nowhere: not in the repository SCSS, not bound by a template, not a documented
 * third-party contract. The option `{ tokens, prefixes }` replaces the repository index (used by the tests).
 */
module.exports = {
  meta: {
    type: 'problem',
    docs: { description: 'Disallow var() on a custom property that has no definition.' },
    schema: [
      {
        type: 'object',
        properties: {
          tokens: { type: 'array', items: { type: 'string' } },
          prefixes: { type: 'array', items: { type: 'string' } },
        },
        additionalProperties: false,
      },
    ],
    messages: {
      undefinedToken: 'Token `{{token}}` is not defined anywhere: define it in the design tokens or fix the name.',
    },
  },
  create(context) {
    const injected = context.options[0]
    const index = injected
      ? { tokens: new Set(injected.tokens ?? []), prefixes: injected.prefixes ?? [] }
      : getDefaultTokenIndex(context.cwd ?? process.cwd())
    // The file being linted always counts, even before the index sees it (new file, fixture).
    const localTokens = declaredTokens(context.sourceCode.text)

    return {
      decl(node) {
        if (node.prop.startsWith('$')) return
        for (const call of findVarCalls(parseValue(node.value))) {
          const { tokenName } = splitVarCall(call)
          // Interpolation (`var(#{$name})`) or any non-literal name cannot be resolved: skipped.
          if (!tokenName || !tokenName.startsWith('--') || tokenName.includes('#{')) continue
          if (!isDefined(index, tokenName, localTokens)) {
            context.report({ node, messageId: 'undefinedToken', data: { token: tokenName } })
          }
        }
      },
    }
  },
}
