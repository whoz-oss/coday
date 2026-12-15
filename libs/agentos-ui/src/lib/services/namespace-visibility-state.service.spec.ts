import { TestBed } from '@angular/core/testing'
import { NAMESPACE_SHOW_ALL_STORAGE_KEY, NamespaceVisibilityStateService } from './namespace-visibility-state.service'

describe('NamespaceVisibilityStateService', () => {
  const create = (): NamespaceVisibilityStateService => {
    TestBed.resetTestingModule()
    return TestBed.inject(NamespaceVisibilityStateService)
  }

  beforeEach(() => localStorage.removeItem(NAMESPACE_SHOW_ALL_STORAGE_KEY))
  afterEach(() => {
    jest.restoreAllMocks()
    localStorage.removeItem(NAMESPACE_SHOW_ALL_STORAGE_KEY)
    TestBed.resetTestingModule()
  })

  it('uses the documented storage key', () => {
    expect(NAMESPACE_SHOW_ALL_STORAGE_KEY).toBe('agentos.sidebar.namespaces.showAll')
  })

  it('is collapsed by default', () => {
    expect(create().showAll()).toBe(false)
  })

  it('reads a stored true', () => {
    localStorage.setItem(NAMESPACE_SHOW_ALL_STORAGE_KEY, 'true')

    expect(create().showAll()).toBe(true)
  })

  it('treats any other stored value as collapsed', () => {
    localStorage.setItem(NAMESPACE_SHOW_ALL_STORAGE_KEY, 'yes')

    expect(create().showAll()).toBe(false)
  })

  it('sets the signal and writes the key', () => {
    const service = create()

    service.setShowAll(true)
    expect(service.showAll()).toBe(true)
    expect(localStorage.getItem(NAMESPACE_SHOW_ALL_STORAGE_KEY)).toBe('true')

    service.setShowAll(false)
    expect(service.showAll()).toBe(false)
    expect(localStorage.getItem(NAMESPACE_SHOW_ALL_STORAGE_KEY)).toBe('false')
  })

  it('toggles and persists', () => {
    const service = create()

    service.toggleShowAll()
    expect(service.showAll()).toBe(true)
    expect(localStorage.getItem(NAMESPACE_SHOW_ALL_STORAGE_KEY)).toBe('true')

    service.toggleShowAll()
    expect(service.showAll()).toBe(false)
    expect(localStorage.getItem(NAMESPACE_SHOW_ALL_STORAGE_KEY)).toBe('false')
  })

  it('survives a reload: a new instance reads what the previous one stored', () => {
    create().setShowAll(true)

    expect(create().showAll()).toBe(true)
  })

  it('does not break when localStorage throws', () => {
    jest.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('denied')
    })
    jest.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('denied')
    })
    const service = create()

    expect(service.showAll()).toBe(false)
    expect(() => service.toggleShowAll()).not.toThrow()
    expect(service.showAll()).toBe(true)
  })
})
