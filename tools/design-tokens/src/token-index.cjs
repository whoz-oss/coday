'use strict'

const fs = require('node:fs')
const path = require('node:path')

/**
 * The token index answers one question: "is this custom property defined somewhere?".
 * Sources, all read from the repository (no hand-maintained list):
 *  - every `--x:` declaration in any *.scss under apps/ and libs/ (token sources, the `--sf-*` bridge, local variables);
 *  - every `[style.--x]` binding in *.html / *.ts under the same roots (values injected by Angular templates);
 *  - the prefixes of `tools/design-tokens/third-party-tokens.json` (Angular Material contracts).
 */

const SCAN_ROOTS = ['apps', 'libs']
const SKIPPED_DIRECTORIES = new Set(['node_modules', 'dist', '.git', '.nx', '.angular', 'coverage'])
const THIRD_PARTY_FILE = path.join(__dirname, '..', 'third-party-tokens.json')

const DECLARATION = /(?:^|[\s;{}(])(--[A-Za-z0-9_-]+)\s*:/g
const STYLE_BINDING = /\[style\.(--[A-Za-z0-9_-]+)\]/g

function collect(text, pattern, into) {
  pattern.lastIndex = 0
  let match
  while ((match = pattern.exec(text)) !== null) into.add(match[1])
}

/** Custom properties declared in a piece of SCSS (also used by the rule for the file being linted). */
function declaredTokens(scssText) {
  const tokens = new Set()
  collect(scssText, DECLARATION, tokens)
  return tokens
}

/** Custom properties bound with `[style.--x]` in an Angular template or component. */
function boundTokens(templateText) {
  const tokens = new Set()
  collect(templateText, STYLE_BINDING, tokens)
  return tokens
}

function listFiles(directory, extensions, found = []) {
  let entries
  try {
    entries = fs.readdirSync(directory, { withFileTypes: true })
  } catch {
    return found
  }
  for (const entry of entries) {
    if (entry.isDirectory()) {
      if (!SKIPPED_DIRECTORIES.has(entry.name)) listFiles(path.join(directory, entry.name), extensions, found)
    } else if (extensions.some((extension) => entry.name.endsWith(extension))) {
      found.push(path.join(directory, entry.name))
    }
  }
  return found
}

function loadThirdParty(file = THIRD_PARTY_FILE) {
  try {
    const parsed = JSON.parse(fs.readFileSync(file, 'utf8'))
    return parsed.map((entry) => entry.prefix)
  } catch {
    return []
  }
}

/** Builds the index from the repository at `root`. */
function buildTokenIndex(root, { thirdPartyFile } = {}) {
  const tokens = new Set()
  for (const scanRoot of SCAN_ROOTS) {
    const directory = path.join(root, scanRoot)
    for (const file of listFiles(directory, ['.scss'])) {
      for (const token of declaredTokens(fs.readFileSync(file, 'utf8'))) tokens.add(token)
    }
    for (const file of listFiles(directory, ['.html', '.ts'])) {
      for (const token of boundTokens(fs.readFileSync(file, 'utf8'))) tokens.add(token)
    }
  }
  return { tokens, prefixes: loadThirdParty(thirdPartyFile) }
}

const cache = new Map()

/** Lazy, once per process and per root. */
function getDefaultTokenIndex(root = process.cwd()) {
  if (!cache.has(root)) cache.set(root, buildTokenIndex(root))
  return cache.get(root)
}

function isDefined(index, name, extraTokens = new Set()) {
  return index.tokens.has(name) || extraTokens.has(name) || index.prefixes.some((prefix) => name.startsWith(prefix))
}

module.exports = { declaredTokens, boundTokens, buildTokenIndex, getDefaultTokenIndex, isDefined, loadThirdParty }
