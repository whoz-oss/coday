import { ExchangeScope, parentEntryPath, validateEntryName } from './exchange-state.service'

/**
 * Dedicated `dataTransfer` type of an exchange item being dragged inside the drawer. Nothing else is set on the
 * drag (no `text/plain`, no `text/uri-list`): a row dropped on the chat composer inserts and attaches nothing.
 */
export const EXCHANGE_DRAG_TYPE = 'application/x-agentos-exchange'

export const CROSS_SCOPE_MESSAGE = 'Files cannot be moved between case files and namespace files.'
export const INTO_ITSELF_MESSAGE = 'A folder cannot be moved into itself.'

/** The item being dragged. */
export interface ExchangeDragSource {
  scope: ExchangeScope
  path: string
  directory: boolean
}

/** A folder that takes drops. An empty [folderPath] is the root of the scope. */
export interface ExchangeDropTarget {
  scope: ExchangeScope
  folderPath: string
}

export type ExchangeDropVerdict =
  | { kind: 'move' }
  /** The item is already in this folder: nothing to do, nothing to say. */
  | { kind: 'noop' }
  | { kind: 'refused'; reason: string }

type DragTypes = readonly string[] | DOMStringList | null | undefined

function hasType(types: DragTypes, type: string): boolean {
  if (!types) return false
  return Array.from(types as ArrayLike<string>).includes(type)
}

/** The drag carries an item of the drawer. */
export function isInternalDrag(types: DragTypes): boolean {
  return hasType(types, EXCHANGE_DRAG_TYPE)
}

/** The drag carries files from the operating system (and is not a drag of the drawer). */
export function isOsFileDrag(types: DragTypes): boolean {
  return hasType(types, 'Files') && !isInternalDrag(types)
}

function trimSlashes(path: string): string {
  return path.replace(/^\/+|\/+$/g, '')
}

/** What dropping [source] on [target] does. Paths are compared segment by segment. */
export function dropVerdict(source: ExchangeDragSource, target: ExchangeDropTarget): ExchangeDropVerdict {
  if (source.scope !== target.scope) return { kind: 'refused', reason: CROSS_SCOPE_MESSAGE }
  const from = trimSlashes(source.path)
  const to = trimSlashes(target.folderPath)
  if (source.directory && (to === from || to.startsWith(`${from}/`))) {
    return { kind: 'refused', reason: INTO_ITSELF_MESSAGE }
  }
  if (parentEntryPath(from) === to) return { kind: 'noop' }
  return { kind: 'move' }
}

/**
 * Instant feedback on a destination folder typed by the user: the message to show, or null when it is acceptable.
 * Empty (or only separators) is the scope root. The server stays the authority.
 */
export function validateFolderPath(path: string): string | null {
  const trimmed = trimSlashes(path.trim())
  if (!trimmed) return null
  for (const segment of trimmed.split('/')) {
    const error = validateEntryName(segment)
    if (error) return error
  }
  return null
}

/** The destination typed by the user, without surrounding blanks and separators. */
export function normalizeFolderPath(path: string): string {
  return trimSlashes(path.trim())
}
