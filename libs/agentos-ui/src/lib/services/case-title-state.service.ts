import { computed, inject, Injectable, Signal, signal } from '@angular/core'
import { CaseControllerService } from '@whoz-oss/agentos-api-client'
import { CaseStateService } from './case-state.service'

/**
 * What a reader may know of the title of a case: not yet (a request is in flight, or has not started), the title, or
 * nothing (the case does not exist, was removed, or the reader may not read it: the server answers 404 for both).
 */
export type CaseTitle = { state: 'pending' } | { state: 'known'; title: string } | { state: 'unavailable' }

const PENDING: CaseTitle = { state: 'pending' }
const UNAVAILABLE: CaseTitle = { state: 'unavailable' }

/**
 * CaseTitleStateService: the title of a case, as the reader is allowed to see it, for the case references of a message.
 *
 * The title is never part of the message: each reader resolves it with their own rights (`GET /api/cases/{id}` answers
 * 404 for a case they cannot read), so a member without access never sees it, and a rename shows up without touching
 * the message.
 *
 * It is seeded from the case list the sidebar already holds ({@link CaseStateService.cases}, renames included), so most
 * references cost no request. An id that list does not know is fetched once: requests in flight are shared and ids are
 * deduplicated. An answer fetched is kept until a reload.
 */
@Injectable({ providedIn: 'root' })
export class CaseTitleStateService {
  private readonly caseController = inject(CaseControllerService)
  private readonly caseState = inject(CaseStateService)

  /** What the requests answered, by case id. Absent while nothing was asked. */
  private readonly fetched = signal<Record<string, CaseTitle>>({})

  /** Ids with a request in flight or already answered: asked once. */
  private readonly requested = new Set<string>()

  private readonly titles = new Map<string, Signal<CaseTitle>>()

  /**
   * The title of a case, reactive. Reading it for an id unknown to the case list starts the request, once. The list wins
   * over what was fetched, since it follows the renames.
   */
  titleOf(caseId: string): Signal<CaseTitle> {
    const id = caseId.toLowerCase()
    let title = this.titles.get(id)
    if (!title) {
      title = computed<CaseTitle>(() => {
        const listed = this.caseState.cases().find((item) => item.id?.toLowerCase() === id)?.title
        if (listed) return { state: 'known', title: listed }
        return this.fetched()[id] ?? PENDING
      })
      this.titles.set(id, title)
    }
    // The request is started on the first read of an id the list does not know. A list that arrives later does not
    // cancel it: asking once is cheaper than racing the list.
    if (!this.requested.has(id) && title().state === 'pending') this.fetch(id)
    return title
  }

  private fetch(id: string): void {
    this.requested.add(id)
    this.caseController.getByIdCase(id).subscribe({
      next: (found) => {
        const next: CaseTitle = found.removed || !found.title ? UNAVAILABLE : { state: 'known', title: found.title }
        this.fetched.update((current) => ({ ...current, [id]: next }))
      },
      // 404 is a case the reader may not read (or that does not exist); any other failure is treated alike: the label
      // falls back to `Case <8 characters>`, which is always right.
      error: () => this.fetched.update((current) => ({ ...current, [id]: UNAVAILABLE })),
    })
  }
}
