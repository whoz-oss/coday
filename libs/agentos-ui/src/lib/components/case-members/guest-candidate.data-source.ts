import { CaseGuestCandidate } from '@whoz-oss/agentos-api-client'
import { AutocompleteDataSource, AutocompleteItem } from '@whoz-oss/design-system'
import { catchError, Observable, of } from 'rxjs'
import { map } from 'rxjs/operators'
import { memberLabel } from '../namespace-members/namespace-members.util'

/** Shortest query worth a server lookup: the server answers nothing below it anyway. */
export const MIN_GUEST_QUERY_LENGTH = 2

/**
 * Autocomplete over the users of the whole platform who could be invited to a case as guests.
 *
 * Unlike the in-memory namespace data source, the candidates are searched on the server at each query (the directory
 * is not loaded by a case admin). The server has already left out who is on the case, the namespace members and the
 * super-admins; [excludedExternalIds] only covers the guests just added and not yet reloaded.
 *
 * The item `id` is the candidate's external id, which is what the guest invitation takes. A failing search yields no
 * suggestion rather than breaking the dialog.
 */
export class GuestCandidateAutocompleteDataSource implements AutocompleteDataSource {
  constructor(
    private readonly searchCandidates: (query: string) => Observable<CaseGuestCandidate[]>,
    private readonly excludedExternalIds: () => Set<string>
  ) {}

  search(query: string): Observable<AutocompleteItem[]> {
    const trimmed = query.trim()
    if (trimmed.length < MIN_GUEST_QUERY_LENGTH) return of([])
    return this.searchCandidates(trimmed).pipe(
      map((candidates) => {
        const excluded = this.excludedExternalIds()
        return candidates
          .filter((candidate) => !excluded.has(candidate.externalId))
          .map((candidate) => ({
            id: candidate.externalId,
            name: memberLabel(candidate),
            description: candidate.email,
          }))
      }),
      catchError((err) => {
        console.warn('[CaseMembers] Guest candidate search failed', err)
        return of([] as AutocompleteItem[])
      })
    )
  }
}
