import { ExchangeFileEntryScopeEnum } from '@whoz-oss/agentos-api-client'
import {
  CROSS_SCOPE_MESSAGE,
  dropVerdict,
  EXCHANGE_DRAG_TYPE,
  INTO_ITSELF_MESSAGE,
  isInternalDrag,
  isOsFileDrag,
  normalizeFolderPath,
  validateFolderPath,
} from './exchange-drag-drop.utils'

const CASE = ExchangeFileEntryScopeEnum.CASE
const NAMESPACE = ExchangeFileEntryScopeEnum.NAMESPACE

describe('exchange drag & drop helpers', () => {
  describe('dropVerdict', () => {
    it('moves a file to another folder', () => {
      expect(dropVerdict({ scope: CASE, path: 'a.md', directory: false }, { scope: CASE, folderPath: 'docs' })).toEqual(
        {
          kind: 'move',
        }
      )
      expect(
        dropVerdict({ scope: CASE, path: 'docs/a.md', directory: false }, { scope: CASE, folderPath: 'other' })
      ).toEqual({ kind: 'move' })
    })

    it('moves a file up to the root', () => {
      expect(
        dropVerdict({ scope: CASE, path: 'docs/a.md', directory: false }, { scope: CASE, folderPath: '' })
      ).toEqual({
        kind: 'move',
      })
    })

    it('does nothing for an item dropped on its own folder', () => {
      expect(
        dropVerdict({ scope: CASE, path: 'docs/a.md', directory: false }, { scope: CASE, folderPath: 'docs' })
      ).toEqual({ kind: 'noop' })
      expect(dropVerdict({ scope: CASE, path: 'a.md', directory: false }, { scope: CASE, folderPath: '' })).toEqual({
        kind: 'noop',
      })
    })

    it('moves a folder to a sibling', () => {
      expect(dropVerdict({ scope: CASE, path: 'docs', directory: true }, { scope: CASE, folderPath: 'other' })).toEqual(
        {
          kind: 'move',
        }
      )
    })

    it('refuses a folder dropped into itself, a child or a grandchild', () => {
      const source = { scope: CASE, path: 'docs', directory: true }
      for (const folderPath of ['docs', 'docs/old', 'docs/old/deep']) {
        expect(dropVerdict(source, { scope: CASE, folderPath })).toEqual({
          kind: 'refused',
          reason: INTO_ITSELF_MESSAGE,
        })
      }
    })

    it('compares whole segments: docs can go into docs2', () => {
      expect(dropVerdict({ scope: CASE, path: 'docs', directory: true }, { scope: CASE, folderPath: 'docs2' })).toEqual(
        {
          kind: 'move',
        }
      )
    })

    it('refuses a move between the case and the namespace', () => {
      expect(
        dropVerdict({ scope: CASE, path: 'a.md', directory: false }, { scope: NAMESPACE, folderPath: 'docs' })
      ).toEqual({ kind: 'refused', reason: CROSS_SCOPE_MESSAGE })
    })
  })

  describe('drag types', () => {
    it('recognises a drag of the drawer', () => {
      expect(isInternalDrag([EXCHANGE_DRAG_TYPE])).toBe(true)
      expect(isInternalDrag(['Files'])).toBe(false)
      expect(isInternalDrag(undefined)).toBe(false)
    })

    it('recognises files of the operating system', () => {
      expect(isOsFileDrag(['Files'])).toBe(true)
      expect(isOsFileDrag(['text/plain'])).toBe(false)
      expect(isOsFileDrag(undefined)).toBe(false)
    })

    it('counts a drag with both types as internal, not as files', () => {
      expect(isInternalDrag(['Files', EXCHANGE_DRAG_TYPE])).toBe(true)
      expect(isOsFileDrag(['Files', EXCHANGE_DRAG_TYPE])).toBe(false)
    })
  })

  describe('validateFolderPath', () => {
    it.each(['', '  ', '/', 'a', 'a/b/', '/a/b'])('accepts %p', (path) => {
      expect(validateFolderPath(path)).toBeNull()
    })

    it.each(['a//b', '..', 'a/../b', 'a\\b', './a'])('refuses %p', (path) => {
      expect(validateFolderPath(path)).not.toBeNull()
    })
  })

  describe('normalizeFolderPath', () => {
    it('trims blanks and separators', () => {
      expect(normalizeFolderPath(' /a/b/ ')).toBe('a/b')
      expect(normalizeFolderPath('/')).toBe('')
    })
  })
})
