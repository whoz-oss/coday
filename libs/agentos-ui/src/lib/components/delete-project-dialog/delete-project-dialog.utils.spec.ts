import { HttpErrorResponse } from '@angular/common/http'
import type { ProjectDeletionPreview } from '@whoz-oss/agentos-api-client'
import {
  confirmsProjectName,
  DELETION_UNAFFECTED,
  deleteErrorMessage,
  deletionConsequences,
} from './delete-project-dialog.utils'

const preview = (over: Partial<ProjectDeletionPreview> = {}): ProjectDeletionPreview => ({
  caseCount: 0,
  runningCaseCount: 0,
  runningCases: [],
  memberCount: 0,
  guestCount: 0,
  fileCount: 0,
  folderCount: 0,
  ...over,
})

describe('confirmsProjectName', () => {
  it('accepts the exact name, and ignores the spaces around what was typed', () => {
    expect(confirmsProjectName('Alpha', 'Alpha')).toBe(true)
    expect(confirmsProjectName('  Alpha  ', 'Alpha')).toBe(true)
    expect(confirmsProjectName('Alpha', '  Alpha ')).toBe(true)
  })

  it('refuses a different name, a different case, a part of the name and nothing', () => {
    expect(confirmsProjectName('alpha', 'Alpha')).toBe(false)
    expect(confirmsProjectName('Alph', 'Alpha')).toBe(false)
    expect(confirmsProjectName('Alpha 2', 'Alpha')).toBe(false)
    expect(confirmsProjectName('', 'Alpha')).toBe(false)
  })

  it('never confirms an empty name, whatever was typed', () => {
    expect(confirmsProjectName('', '')).toBe(false)
    expect(confirmsProjectName('   ', '   ')).toBe(false)
  })
})

describe('deletionConsequences', () => {
  const whats = (over: Partial<ProjectDeletionPreview>) => deletionConsequences(preview(over)).map((line) => line.what)

  it('always lists the cases, sub-cases included, gone for every member for good', () => {
    const [cases] = deletionConsequences(preview({ caseCount: 3 }))

    expect(cases.what).toBe('3 cases')
    expect(cases.detail).toContain('sub-cases included')
    expect(cases.detail).toContain('every member')
    expect(cases.detail).toContain('cannot be restored from Coday')
  })

  it('uses the singular for one of anything, the cases included', () => {
    expect(whats({ caseCount: 1, memberCount: 1, guestCount: 1, fileCount: 1, folderCount: 1 })).toEqual([
      '1 case',
      '1 member',
      '1 guest',
      '1 file and 1 folder',
    ])
  })

  it('says there are no cases when a project has none, rather than hiding the line', () => {
    expect(whats({})).toEqual(['0 cases'])
  })

  it('lists the members and the guests apart, because a guest loses their only access', () => {
    const lines = deletionConsequences(preview({ caseCount: 1, memberCount: 4, guestCount: 2 }))

    expect(lines.map((line) => line.what)).toEqual(['1 case', '4 members', '2 guests'])
    expect(lines[1].detail).toContain('lose their place')
    expect(lines[2].detail).toContain('only access')
  })

  it('says nothing of guests, members or files that are not there', () => {
    expect(whats({ caseCount: 2 })).toEqual(['2 cases'])
    expect(whats({ caseCount: 2, guestCount: 1 })).toEqual(['2 cases', '1 guest'])
    expect(whats({ caseCount: 2, memberCount: 1 })).toEqual(['2 cases', '1 member'])
  })

  it('says the files are permanently deleted, the memory included, with the folders', () => {
    const lines = deletionConsequences(preview({ caseCount: 1, fileCount: 7, folderCount: 2 }))
    const files = lines[lines.length - 1]

    expect(files.what).toBe('7 files and 2 folders')
    expect(files.detail).toContain('permanently deleted')
    expect(files.detail).toContain('MEMORY.md')
  })

  it('does not mention folders when there are none', () => {
    expect(whats({ caseCount: 1, fileCount: 3 })).toEqual(['1 case', '3 files'])
  })

  it('lists the files even when there are only folders', () => {
    expect(whats({ caseCount: 1, folderCount: 2 })).toEqual(['1 case', '0 files and 2 folders'])
  })

  it('says what stays untouched: the agents and the integrations of the namespace', () => {
    expect(DELETION_UNAFFECTED).toBe('The agents and the integrations of the namespace are not affected.')
  })
})

describe('deleteErrorMessage', () => {
  const failure = (status: number) => new HttpErrorResponse({ status })

  it('says a case is running on a 409', () => {
    expect(deleteErrorMessage(failure(409))).toContain('running')
  })

  it('says the project is gone, or no longer deletable, on a 403 and a 404', () => {
    expect(deleteErrorMessage(failure(403))).toContain('no longer')
    expect(deleteErrorMessage(failure(404))).toContain('no longer')
  })

  it('falls back on a generic sentence for anything else, an error that is no HTTP error included', () => {
    expect(deleteErrorMessage(failure(500))).toContain('could not be deleted')
    expect(deleteErrorMessage(new Error('boom'))).toContain('could not be deleted')
    expect(deleteErrorMessage(null)).toContain('could not be deleted')
  })
})
