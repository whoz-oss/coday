'use strict'

/**
 * Tiny tokenizer for a CSS/SCSS declaration value. It is not a full parser: it only has to find functions, commas and
 * words, and to survive SCSS interpolation (`#{...}`), strings and `url(...)`.
 *
 * Node shapes:
 *  - { type: 'word', value }
 *  - { type: 'string', value }
 *  - { type: 'div', value: ',' | '/' }
 *  - { type: 'function', name, nodes, raw }   (`name` is '' for a bare parenthesis group)
 */

const WHITESPACE = /\s/

function skipInterpolation(source, index) {
  // source[index] === '#' and source[index + 1] === '{'
  let depth = 0
  for (let i = index + 1; i < source.length; i++) {
    if (source[i] === '{') depth++
    else if (source[i] === '}') {
      depth--
      if (depth === 0) return i + 1
    }
  }
  return source.length
}

function readString(source, index) {
  const quote = source[index]
  let i = index + 1
  while (i < source.length) {
    if (source[i] === '\\') {
      i += 2
      continue
    }
    if (source[i] === quote) return i + 1
    i++
  }
  return source.length
}

function parseNodes(source, start, insideFunction) {
  const nodes = []
  let i = start
  while (i < source.length) {
    const char = source[i]
    if (WHITESPACE.test(char)) {
      i++
      continue
    }
    if (char === ')') {
      i++
      if (insideFunction) return { nodes, end: i }
      continue
    }
    if (char === ',' || char === '/') {
      nodes.push({ type: 'div', value: char })
      i++
      continue
    }
    if (char === '"' || char === "'") {
      const end = readString(source, i)
      nodes.push({ type: 'string', value: source.slice(i, end) })
      i = end
      continue
    }

    const wordStart = i
    while (i < source.length) {
      const current = source[i]
      if (current === '#' && source[i + 1] === '{') {
        i = skipInterpolation(source, i)
        continue
      }
      if (WHITESPACE.test(current) || current === ',' || current === '/' || current === ')' || current === '(') break
      if (current === '"' || current === "'") break
      i++
    }
    const word = source.slice(wordStart, i)

    if (source[i] === '(') {
      if (word.toLowerCase() === 'url') {
        const close = source.indexOf(')', i)
        const end = close === -1 ? source.length : close + 1
        nodes.push({ type: 'function', name: word, nodes: [], raw: source.slice(wordStart, end) })
        i = end
        continue
      }
      const inner = parseNodes(source, i + 1, true)
      nodes.push({ type: 'function', name: word, nodes: inner.nodes, raw: source.slice(wordStart, inner.end) })
      i = inner.end
      continue
    }

    if (word === '') {
      i++
      continue
    }
    nodes.push({ type: 'word', value: word })
  }
  return { nodes, end: source.length }
}

function parseValue(source) {
  return parseNodes(String(source ?? ''), 0, false).nodes
}

function walk(nodes, visit) {
  for (const node of nodes) {
    visit(node)
    if (node.type === 'function') walk(node.nodes, visit)
  }
}

function isVarCall(node) {
  return node.type === 'function' && node.name.toLowerCase() === 'var'
}

function containsVar(nodes) {
  let found = false
  walk(nodes, (node) => {
    if (isVarCall(node)) found = true
  })
  return found
}

/** SCSS variables (`$x`) and interpolation (`#{...}`) are resolved at compile time: the value is not a literal. */
function hasDynamicPart(nodes) {
  let found = false
  walk(nodes, (node) => {
    if (node.type === 'word' && (node.value.includes('$') || node.value.includes('#{'))) found = true
    if (node.type === 'function' && node.name.includes('#{')) found = true
  })
  return found
}

function findVarCalls(nodes) {
  const calls = []
  walk(nodes, (node) => {
    if (isVarCall(node)) calls.push(node)
  })
  return calls
}

/**
 * Splits a `var(--name, fallback)` call.
 * `tokenName` is null when the name is not a plain word (interpolation, ...).
 * `fallback` is null when there is no comma.
 */
function splitVarCall(call) {
  const commaIndex = call.nodes.findIndex((node) => node.type === 'div' && node.value === ',')
  const nameNodes = commaIndex === -1 ? call.nodes : call.nodes.slice(0, commaIndex)
  const fallback = commaIndex === -1 ? null : call.nodes.slice(commaIndex + 1)
  const tokenName = nameNodes.length === 1 && nameNodes[0].type === 'word' ? nameNodes[0].value : null
  return { tokenName, fallback }
}

module.exports = { parseValue, walk, isVarCall, containsVar, hasDynamicPart, findVarCalls, splitVarCall }
