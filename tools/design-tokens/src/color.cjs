'use strict'

const { NAMED_COLORS } = require('./named-colors.cjs')
const { containsVar, hasDynamicPart } = require('./value.cjs')

const COLOR_FUNCTIONS = new Set(['rgb', 'rgba', 'hsl', 'hsla', 'hwb', 'lab', 'lch', 'oklab', 'oklch', 'color'])
const HEX_COLOR = /^#(?:[0-9a-f]{3,4}|[0-9a-f]{6}|[0-9a-f]{8})$/i

/**
 * Properties whose values are identifiers, not colours: a word like `tan` or `gold` there is a name, never a colour.
 * Hex colours and colour functions are still checked on these properties.
 */
const PROPERTIES_WITHOUT_NAMED_COLORS = new Set([
  'font-family',
  'font',
  'content',
  'quotes',
  'src',
  'animation',
  'animation-name',
  'transition-property',
  'will-change',
  'grid-area',
  'grid-row',
  'grid-column',
  'grid-template-areas',
  'counter-reset',
  'counter-increment',
  'view-transition-name',
  'container-name',
  'anchor-name',
])

function namedColorsApplyTo(prop) {
  return !PROPERTIES_WITHOUT_NAMED_COLORS.has(String(prop).toLowerCase())
}

/**
 * Colour literals found in a parsed value, as source text.
 * - `var(...)` is skipped entirely: its fallback belongs to the `no-color-fallback` rule.
 * - a colour function whose arguments contain `var(...)`, a SCSS variable or interpolation is not a literal.
 * - `url(...)` is skipped.
 */
function colorLiterals(nodes, { checkNamed = true } = {}) {
  const found = []

  const visit = (list, allowNamed) => {
    for (const node of list) {
      if (node.type === 'word') {
        if (HEX_COLOR.test(node.value)) found.push(node.value)
        else if (allowNamed && NAMED_COLORS.has(node.value.toLowerCase())) found.push(node.value)
      } else if (node.type === 'function') {
        const name = node.name.toLowerCase()
        if (name === 'var' || name === 'url') continue
        if (COLOR_FUNCTIONS.has(name)) {
          if (!containsVar(node.nodes) && !hasDynamicPart(node.nodes)) found.push(node.raw)
          continue
        }
        // Sass module calls (`map.get($m, red)`) take keys, not colours.
        visit(node.nodes, allowNamed && !name.includes('.'))
      }
    }
  }

  visit(nodes, checkNamed)
  return found
}

module.exports = { colorLiterals, namedColorsApplyTo, COLOR_FUNCTIONS, HEX_COLOR }
