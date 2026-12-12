import type { ProjectListItem } from '@whoz-oss/agentos-api-client'
import {
  isProjectExpanded,
  PROJECT_NODES_STORAGE_KEY,
  readStoredProjectNodes,
  sortProjectsByActivity,
  storeProjectNodes,
} from './project-order'

describe('project order', () => {
  const project = (name: string, over: Partial<ProjectListItem> = {}): ProjectListItem => ({
    id: name,
    namespaceId: 'ns',
    name,
    accessible: true,
    ...over,
  })

  describe('sortProjectsByActivity', () => {
    it('puts the most recently active project first', () => {
      const sorted = sortProjectsByActivity([
        project('old', { lastActivityAt: '2026-12-01T10:00:00Z' }),
        project('new', { lastActivityAt: '2026-12-10T10:00:00Z' }),
        project('mid', { lastActivityAt: '2026-12-05T10:00:00Z' }),
      ])

      expect(sorted.map((p) => p.name)).toEqual(['new', 'mid', 'old'])
    })

    it('lists the projects with no case after the active ones, by name', () => {
      const sorted = sortProjectsByActivity([
        project('zeta'),
        project('active', { lastActivityAt: '2026-12-01T10:00:00Z' }),
        project('alpha'),
      ])

      expect(sorted.map((p) => p.name)).toEqual(['active', 'alpha', 'zeta'])
    })

    it('lists the locked projects last, by name, whatever their date', () => {
      const sorted = sortProjectsByActivity([
        project('locked-b', { accessible: false, lastActivityAt: '2026-12-11T10:00:00Z' }),
        project('empty'),
        project('locked-a', { accessible: false }),
        project('active', { lastActivityAt: '2026-12-01T10:00:00Z' }),
      ])

      expect(sorted.map((p) => p.name)).toEqual(['active', 'empty', 'locked-a', 'locked-b'])
    })

    it('breaks a tie on the date with the name, and does not change its input', () => {
      const input = [
        project('b', { lastActivityAt: '2026-12-01T10:00:00Z' }),
        project('a', { lastActivityAt: '2026-12-01T10:00:00Z' }),
      ]

      expect(sortProjectsByActivity(input).map((p) => p.name)).toEqual(['a', 'b'])
      expect(input.map((p) => p.name)).toEqual(['b', 'a'])
    })
  })

  describe('stored fold choices', () => {
    afterEach(() => localStorage.clear())

    it('reads none when nothing is stored', () => {
      expect(readStoredProjectNodes()).toEqual({})
    })

    it('gives back what was stored', () => {
      storeProjectNodes({ 'p-1': true, 'p-2': false })

      expect(readStoredProjectNodes()).toEqual({ 'p-1': true, 'p-2': false })
    })

    it('ignores what is not an object of booleans', () => {
      localStorage.setItem(PROJECT_NODES_STORAGE_KEY, '[1,2]')
      expect(readStoredProjectNodes()).toEqual({})

      localStorage.setItem(PROJECT_NODES_STORAGE_KEY, '{not json')
      expect(readStoredProjectNodes()).toEqual({})

      localStorage.setItem(PROJECT_NODES_STORAGE_KEY, JSON.stringify({ ok: true, bad: 'yes' }))
      expect(readStoredProjectNodes()).toEqual({ ok: true })
    })
  })

  describe('isProjectExpanded', () => {
    it('folds every project by default', () => {
      expect(isProjectExpanded('p-1', null, {})).toBe(false)
      expect(isProjectExpanded('p-1', 'p-2', {})).toBe(false)
    })

    it('unfolds the project in view', () => {
      expect(isProjectExpanded('p-1', 'p-1', {})).toBe(true)
    })

    it('lets an explicit choice win over the project in view', () => {
      expect(isProjectExpanded('p-1', 'p-1', { 'p-1': false })).toBe(false)
      expect(isProjectExpanded('p-1', null, { 'p-1': true })).toBe(true)
    })
  })
})
