import hljsCore from 'highlight.js/lib/core'
import bash from 'highlight.js/lib/languages/bash'
import css from 'highlight.js/lib/languages/css'
import diff from 'highlight.js/lib/languages/diff'
import dockerfile from 'highlight.js/lib/languages/dockerfile'
import java from 'highlight.js/lib/languages/java'
import javascript from 'highlight.js/lib/languages/javascript'
import json from 'highlight.js/lib/languages/json'
import kotlin from 'highlight.js/lib/languages/kotlin'
import markdown from 'highlight.js/lib/languages/markdown'
import python from 'highlight.js/lib/languages/python'
import scss from 'highlight.js/lib/languages/scss'
import shell from 'highlight.js/lib/languages/shell'
import sql from 'highlight.js/lib/languages/sql'
import typescript from 'highlight.js/lib/languages/typescript'
import xml from 'highlight.js/lib/languages/xml'
import yaml from 'highlight.js/lib/languages/yaml'

/** Minimum relevance of the best auto-detected language for the block to be highlighted. */
export const AUTO_DETECT_MIN_RELEVANCE = 5
/** A block of fewer lines is too short to be detected reliably: it stays plain. */
export const AUTO_DETECT_MIN_LINES = 3
/** Auto-detection tries every grammar: a block above these bounds stays plain, to keep rendering cheap. */
export const AUTO_DETECT_MAX_LINES = 500
export const AUTO_DETECT_MAX_CHARS = 20_000
/** Declared languages that mean "no highlighting". */
const PLAIN_LANGUAGES: ReadonlySet<string> = new Set(['text', 'plaintext', 'txt'])

// A dedicated instance: the registration must not leak into the global highlight.js that other code may use.
const hljs = hljsCore.newInstance()

// Aliases (ts, js, sh, zsh, yml, kt, py, html, md, docker, console...) come with these grammars.
const GRAMMARS = {
  typescript,
  javascript,
  json,
  bash,
  shell,
  python,
  kotlin,
  java,
  yaml,
  sql,
  xml,
  css,
  scss,
  diff,
  markdown,
  dockerfile,
}
for (const [name, grammar] of Object.entries(GRAMMARS)) hljs.registerLanguage(name, grammar)

// Markdown matches almost any prose: left out of auto-detection (it can still be declared).
const AUTO_DETECT_SUBSET = hljs.listLanguages().filter((name) => name !== 'markdown')

/**
 * Highlighted HTML of `code` and the language it carries, or `null` when the block must stay plain.
 *
 * - a declared language (first word of the fence info string, alias accepted) is used when registered;
 * - `text`, `plaintext`, `txt` and an unknown language stay plain;
 * - without a declared language the block is auto-detected, and kept only when the detection is confident
 *   (long enough, not too long, relevance above the threshold).
 *
 * The returned HTML is escaped by highlight.js, and its text content is exactly `code`. Never throws: any failure of
 * highlight.js means a plain block.
 */
export function highlightCode(code: string, lang: string | undefined): { html: string; language: string } | null {
  try {
    const declared = (lang ?? '').trim().split(/\s+/)[0]
    const name = declared.toLowerCase()
    if (PLAIN_LANGUAGES.has(name)) return null
    if (name) {
      if (!hljs.getLanguage(name)) return null
      return { html: hljs.highlight(code, { language: name, ignoreIllegals: true }).value, language: declared }
    }
    const lines = code.split('\n').length
    const tooShortOrLong = lines < AUTO_DETECT_MIN_LINES || lines > AUTO_DETECT_MAX_LINES
    if (tooShortOrLong || code.length > AUTO_DETECT_MAX_CHARS) return null
    const detected = hljs.highlightAuto(code, AUTO_DETECT_SUBSET)
    if (!detected.language || detected.relevance < AUTO_DETECT_MIN_RELEVANCE) return null
    return { html: detected.value, language: detected.language }
  } catch {
    return null
  }
}
