import { TestBed } from '@angular/core/testing'
import { COMPOSER_DRAFT_KEY_PREFIX, ComposerDraftService } from './composer-draft.service'

describe('ComposerDraftService', () => {
  let service: ComposerDraftService

  beforeEach(() => {
    localStorage.clear()
    service = TestBed.inject(ComposerDraftService)
  })

  afterEach(() => {
    jest.restoreAllMocks()
    localStorage.clear()
  })

  it('returns an empty text when there is no draft', () => {
    expect(service.load('c-1')).toBe('')
  })

  it('returns the saved text as typed, without trimming it', () => {
    service.save('c-1', '  hello\n')

    expect(service.load('c-1')).toBe('  hello\n')
    expect(localStorage.getItem(COMPOSER_DRAFT_KEY_PREFIX + 'c-1')).toBe('  hello\n')
  })

  it('removes the draft when the text is blank or whitespace only', () => {
    service.save('c-1', 'hello')

    service.save('c-1', '  \n ')

    expect(localStorage.getItem(COMPOSER_DRAFT_KEY_PREFIX + 'c-1')).toBeNull()
    expect(service.load('c-1')).toBe('')
  })

  it('never stores a blank text', () => {
    service.save('c-1', '')

    expect(localStorage.length).toBe(0)
  })

  it('clears the draft', () => {
    service.save('c-1', 'hello')

    service.clear('c-1')

    expect(service.load('c-1')).toBe('')
    expect(localStorage.getItem(COMPOSER_DRAFT_KEY_PREFIX + 'c-1')).toBeNull()
  })

  it('keeps the drafts of two cases independent', () => {
    service.save('c-1', 'draft one')
    service.save('c-2', 'draft two')

    expect(service.load('c-1')).toBe('draft one')
    expect(service.load('c-2')).toBe('draft two')

    service.clear('c-1')

    expect(service.load('c-1')).toBe('')
    expect(service.load('c-2')).toBe('draft two')
  })

  it.each([null, undefined, ''])('does nothing for the case id %p', (caseId) => {
    service.save(caseId, 'hello')
    service.clear(caseId)

    expect(service.load(caseId)).toBe('')
    expect(localStorage.length).toBe(0)
  })

  it('ignores a storage that throws', () => {
    jest.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('denied')
    })
    jest.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('quota')
    })
    jest.spyOn(Storage.prototype, 'removeItem').mockImplementation(() => {
      throw new Error('denied')
    })

    expect(() => service.save('c-1', 'hello')).not.toThrow()
    expect(() => service.save('c-1', '  ')).not.toThrow()
    expect(() => service.clear('c-1')).not.toThrow()
    expect(service.load('c-1')).toBe('')
  })
})
