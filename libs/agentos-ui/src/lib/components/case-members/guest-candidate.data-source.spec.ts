import { CaseGuestCandidate } from '@whoz-oss/agentos-api-client'
import { firstValueFrom, of, throwError } from 'rxjs'
import { GuestCandidateAutocompleteDataSource } from './guest-candidate.data-source'

describe('GuestCandidateAutocompleteDataSource', () => {
  const jane: CaseGuestCandidate = {
    id: 'u-1',
    externalId: 'jane-login',
    email: 'jane@acme.com',
    firstname: 'Jane',
    lastname: 'Doe',
  }
  const bob: CaseGuestCandidate = { id: 'u-2', externalId: 'bob@acme.com', email: 'bob@acme.com' }

  it.each(['', ' ', 'a', '  a  '])(
    'searches nothing, without calling the server, for the query "%s"',
    async (query) => {
      const search = jest.fn().mockReturnValue(of([jane]))
      const dataSource = new GuestCandidateAutocompleteDataSource(search, () => new Set())

      expect(await firstValueFrom(dataSource.search(query))).toEqual([])
      expect(search).not.toHaveBeenCalled()
    }
  )

  it('asks the server for the trimmed query and maps each candidate to an item keyed on the external id', async () => {
    const search = jest.fn().mockReturnValue(of([jane, bob]))
    const dataSource = new GuestCandidateAutocompleteDataSource(search, () => new Set())

    const items = await firstValueFrom(dataSource.search(' ja '))

    expect(search).toHaveBeenCalledWith('ja')
    expect(items).toEqual([
      { id: 'jane-login', name: 'Jane Doe', description: 'jane@acme.com' },
      { id: 'bob@acme.com', name: 'bob@acme.com', description: 'bob@acme.com' },
    ])
  })

  it('drops the external ids that are excluded, read at each search', async () => {
    const excluded = new Set<string>()
    const dataSource = new GuestCandidateAutocompleteDataSource(
      () => of([jane, bob]),
      () => excluded
    )
    expect((await firstValueFrom(dataSource.search('ac'))).map((i) => i.id)).toEqual(['jane-login', 'bob@acme.com'])

    excluded.add('jane-login')

    expect((await firstValueFrom(dataSource.search('ac'))).map((i) => i.id)).toEqual(['bob@acme.com'])
  })

  it('yields no suggestion when the search fails', async () => {
    jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    const dataSource = new GuestCandidateAutocompleteDataSource(
      () => throwError(() => ({ status: 500 })),
      () => new Set()
    )

    expect(await firstValueFrom(dataSource.search('jane'))).toEqual([])
  })
})
