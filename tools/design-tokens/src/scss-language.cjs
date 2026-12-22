'use strict'

const postcssScss = require('postcss-scss')
const { ConfigCommentParser, Directive, TextSourceCodeBase, VisitNodeStep } = require('@eslint/plugin-kit')

/**
 * ESLint 9 "language" for SCSS, built on postcss-scss (https://eslint.org/docs/latest/extend/languages).
 *
 * The AST is the postcss AST (`root`, `rule`, `atrule`, `decl`, `comment`); each node receives ESLint-style `loc`
 * (1-based line and column, exclusive end) and `range` (offsets) so that ESLint can report and apply directives.
 */

const VISITOR_KEYS = {
  root: ['nodes'],
  rule: ['nodes'],
  atrule: ['nodes'],
  decl: [],
  comment: [],
}

const DISABLE_LABELS = new Set(['eslint-disable', 'eslint-enable', 'eslint-disable-next-line', 'eslint-disable-line'])

function lineStartsOf(text) {
  const starts = [0]
  for (let i = text.indexOf('\n'); i !== -1; i = text.indexOf('\n', i + 1)) starts.push(i + 1)
  return starts
}

function annotate(root, text) {
  const lineStarts = lineStartsOf(text)
  const offsetOf = (line, column) => (lineStarts[line - 1] ?? 0) + column - 1

  const visit = (node) => {
    const start = node.source?.start
    if (start) {
      // postcss `end.column` is the column of the last character (inclusive); ESLint wants an exclusive end.
      const end = node.source.end ?? start
      node.loc = {
        start: { line: start.line, column: start.column },
        end: { line: end.line, column: end.column + 1 },
      }
      node.range = [offsetOf(start.line, start.column), offsetOf(end.line, end.column) + 1]
    }
    if (Array.isArray(node.nodes)) node.nodes.forEach(visit)
  }

  const lastLine = lineStarts.length
  root.loc = {
    start: { line: 1, column: 1 },
    end: { line: lastLine, column: text.length - lineStarts[lastLine - 1] + 1 },
  }
  root.range = [0, text.length]
  root.nodes.forEach(visit)
}

class ScssSourceCode extends TextSourceCodeBase {
  constructor({ text, ast }) {
    super({ text, ast })
    this.visitorKeys = VISITOR_KEYS
    annotate(ast, text)
  }

  getParent(node) {
    return node.parent
  }

  *traverse() {
    const walk = function* (node) {
      yield new VisitNodeStep({ target: node, phase: 1, args: [node] })
      if (Array.isArray(node.nodes)) {
        for (const child of node.nodes) yield* walk(child)
      }
      yield new VisitNodeStep({ target: node, phase: 2, args: [node] })
    }
    yield* walk(this.ast)
  }

  /**
   * The justified-exception mechanism: `/* eslint-disable-next-line design-tokens/no-literal-color -- reason *\/`.
   * A directive without justification is reported: an exception must say why.
   */
  getDisableDirectives() {
    const parser = new ConfigCommentParser()
    const directives = []
    const problems = []

    const visit = (node) => {
      if (node.type === 'comment') {
        const parsed = parser.parseDirective(node.text)
        if (parsed && DISABLE_LABELS.has(parsed.label)) {
          directives.push(
            new Directive({
              type: parsed.label.slice('eslint-'.length),
              node,
              value: parsed.value,
              justification: parsed.justification,
            })
          )
          if (parsed.label !== 'eslint-enable' && !parsed.justification) {
            problems.push({
              ruleId: null,
              message: `'${parsed.label}' needs a justification: add \`-- reason\` after the rule name.`,
              loc: node.loc,
            })
          }
        }
      }
      if (Array.isArray(node.nodes)) node.nodes.forEach(visit)
    }
    visit(this.ast)

    return { directives, problems }
  }
}

const scss = {
  fileType: 'text',
  lineStart: 1,
  columnStart: 1,
  nodeTypeKey: 'type',
  visitorKeys: VISITOR_KEYS,

  validateLanguageOptions() {},

  parse(file) {
    try {
      const ast = postcssScss.parse(String(file.body), { from: file.path })
      return { ok: true, ast }
    } catch (error) {
      return {
        ok: false,
        errors: [{ message: error.reason ?? error.message, line: error.line ?? 1, column: error.column ?? 1 }],
      }
    }
  },

  createSourceCode(file, parseResult) {
    return new ScssSourceCode({ text: String(file.body), ast: parseResult.ast })
  },
}

module.exports = { scss, ScssSourceCode }
