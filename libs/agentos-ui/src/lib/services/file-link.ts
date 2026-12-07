/** A file reference found in an agent reply: a path, with the position to open when there is one. */
export interface FileReference {
  path: string
  line?: number
  column?: number
}

/**
 * An optional `/`, `./` or `../` prefix, then `[\w.@+-]` segments joined by `/`, the last one with a 1-10 character
 * extension, then an optional `:line` and `:line:column`. Group 1 is the path without its position.
 */
const FILE_REFERENCE_PATTERN = /^((?:\.{1,2}\/|\/)?(?:[\w.@+-]+\/)*[\w.@+-]*\.[A-Za-z0-9]{1,10})(?::(\d+)(?::(\d+))?)?$/

/** Extensions a bare name may carry without a `:line`. `js` is left out, so `Node.js` stays plain code. */
const BARE_FILE_EXTENSION = /\.(?:ts|kt|json|md|scss|ya?ml|html|groovy|sh|java|gradle|xml)$/

const HTML_ESCAPES: Readonly<Record<string, string>> = {
  '&': '&amp;',
  '<': '&lt;',
  '>': '&gt;',
  '"': '&quot;',
  "'": '&#39;',
}

/**
 * Parses the text of a code span as a file reference (`src/a.ts`, `Case.kt:21`, `/abs/x.kt:10:5`), or returns null.
 * A bare name needs a `:line` suffix or a common source extension (`package.json`), so `user.name` stays plain code.
 */
export function parseFileReference(text: string): FileReference | null {
  if (text.includes('://')) return null
  const match = FILE_REFERENCE_PATTERN.exec(text)
  if (!match) return null
  const path = match[1] ?? ''
  const line: string | undefined = match[2]
  const column: string | undefined = match[3]
  // A `.` or `..` segment is not a path, except the leading `./` or `../` the pattern already takes.
  const body = path.replace(/^(?:\.{1,2}\/|\/)/, '')
  if (body.split('/').some((segment) => /^\.+$/.test(segment))) return null
  if (line === undefined && !path.includes('/') && !BARE_FILE_EXTENSION.test(path)) return null
  return {
    path,
    line: line === undefined ? undefined : Number(line),
    column: column === undefined ? undefined : Number(column),
  }
}

function isAbsolutePath(path: string): boolean {
  return path.startsWith('/')
}

/**
 * The path of a referenced file relative to the project folder, or null when the file is not inside it: an absolute
 * path elsewhere, or one that climbs out with `../`. Nothing is looked up: a relative path is taken from the root.
 */
export function projectPathOf(root: string, path: string): string | null {
  if (!isAbsolutePath(path)) return path.startsWith('../') ? null : path.replace(/^\.\//, '')
  const folder = `${root.replace(/\/+$/, '')}/`
  return path.startsWith(folder) ? path.slice(folder.length) : null
}

/** The absolute path of a file given by its path in the project ([projectPathOf]). */
export function resolveFilePath(root: string, projectPath: string): string {
  return `${root.replace(/\/+$/, '')}/${projectPath}`
}

/** Fills an IDE URL template: `{file}` is the URL-encoded absolute path, `{line}` and `{column}` default to 1. */
export function buildIdeUrl(template: string, absPath: string, line?: number, column?: number): string {
  return template
    .replace(/\{file\}/g, () => encodeURIComponent(absPath))
    .replace(/\{line\}/g, () => String(line ?? 1))
    .replace(/\{column\}/g, () => String(column ?? 1))
}

export function escapeHtml(text: string): string {
  return text.replace(/[&<>"']/g, (char) => HTML_ESCAPES[char] ?? char)
}

/**
 * Markup of a file reference rendered as a code span. `escapedText` is the code text already HTML-escaped; the
 * attribute values are escaped here. `ref.path` is the path in the project. The link keeps `href="#"`: the click handler
 * of the chat reads the data attributes and opens the file where the user chose.
 */
export function renderFileCodespan(escapedText: string, ref: FileReference): string {
  const line = ref.line === undefined ? '' : ` data-line="${ref.line}"`
  const column = ref.column === undefined ? '' : ` data-column="${ref.column}"`
  return (
    `<a class="agentos-file-link" href="#" data-file="${escapeHtml(ref.path)}"${line}${column} ` +
    `title="Open file"><code>${escapedText}</code></a>`
  )
}
