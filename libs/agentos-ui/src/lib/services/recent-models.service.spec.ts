import { TestBed } from '@angular/core/testing'
import { RECENT_MODELS_KEY, RecentModelsService } from './recent-models.service'

describe('RecentModelsService', () => {
  const create = () => {
    TestBed.resetTestingModule()
    return TestBed.inject(RecentModelsService)
  }

  beforeEach(() => localStorage.clear())
  afterEach(() => {
    jest.restoreAllMocks()
    localStorage.clear()
  })

  it('starts empty', () => {
    expect(create().recent()).toEqual([])
  })

  it('puts the latest model first and stores the list', () => {
    const service = create()

    service.record('BIG')
    service.record('SMALL')

    expect(service.recent()).toEqual(['SMALL', 'BIG'])
    expect(JSON.parse(localStorage.getItem(RECENT_MODELS_KEY)!)).toEqual(['SMALL', 'BIG'])
  })

  it('reads the stored list back on a new instance', () => {
    create().record('BIG')

    expect(create().recent()).toEqual(['BIG'])
  })

  it('moves a model recorded again to the front, once, whatever its case, with its latest spelling', () => {
    const service = create()
    service.record('big')
    service.record('SMALL')

    service.record('BIG')

    expect(service.recent()).toEqual(['BIG', 'SMALL'])
  })

  it('keeps the four latest models', () => {
    const service = create()

    for (const name of ['a', 'b', 'c', 'd', 'e']) service.record(name)

    expect(service.recent()).toEqual(['e', 'd', 'c', 'b'])
  })

  it('ignores Default (null, blank)', () => {
    const service = create()

    service.record(null)
    service.record('  ')

    expect(service.recent()).toEqual([])
    expect(localStorage.getItem(RECENT_MODELS_KEY)).toBeNull()
  })

  it.each(['not json', '{"a":1}', '"BIG"'])('reads the invalid stored value %p as empty', (stored) => {
    localStorage.setItem(RECENT_MODELS_KEY, stored)

    expect(create().recent()).toEqual([])
  })

  it('drops the entries that are not names', () => {
    localStorage.setItem(RECENT_MODELS_KEY, JSON.stringify(['BIG', 3, null, '', 'SMALL']))

    expect(create().recent()).toEqual(['BIG', 'SMALL'])
  })

  it('ignores a storage that throws, and still remembers for the session', () => {
    jest.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('denied')
    })
    jest.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('quota')
    })
    const service = create()

    expect(service.recent()).toEqual([])
    expect(() => service.record('BIG')).not.toThrow()
    expect(service.recent()).toEqual(['BIG'])
  })
})
