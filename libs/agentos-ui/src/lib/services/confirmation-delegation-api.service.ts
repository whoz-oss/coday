import { HttpClient } from '@angular/common/http'
import { inject, Injectable } from '@angular/core'
import { Configuration } from '@whoz-oss/agentos-api-client'
import { Observable } from 'rxjs'
import {
  CaseConfirmationDelegationRequest,
  ConfirmationAnswerability,
  ConfirmationDelegation,
} from './confirmation-delegation.models'

/**
 * ConfirmationDelegationApiService: the HTTP layer of the confirmation delegation, one method per endpoint, no state.
 *
 * Like [CaseAgentRoomApiService], it goes through `HttpClient` and the base path of `Configuration`, because these
 * endpoints are not in the generated client yet (`libs/agentos-api-client/src/lib` is never edited by hand).
 */
@Injectable({ providedIn: 'root' })
export class ConfirmationDelegationApiService {
  private readonly http = inject(HttpClient)
  private readonly config = inject(Configuration)

  private caseUrl(caseId: string): string {
    return `${this.config.basePath}/api/cases/${caseId}`
  }

  /**
   * GET /api/cases/{caseId}/confirmations/{pendingEventId}/answerability: whether the caller may approve or reject the
   * pending confirmation, with the server's reason when not. 404 when it is no longer pending.
   */
  answerability(caseId: string, pendingEventId: string): Observable<ConfirmationAnswerability> {
    return this.http.get<ConfirmationAnswerability>(
      `${this.caseUrl(caseId)}/confirmations/${encodeURIComponent(pendingEventId)}/answerability`
    )
  }

  /**
   * PUT /api/cases/{caseId}/confirmation-delegation: sets the case setting, or removes it with null. 400 (with a
   * message) when it widens the tools of the namespace or the namespace does not allow it.
   */
  setCaseDelegation(caseId: string, delegation: ConfirmationDelegation | null): Observable<unknown> {
    const body: CaseConfirmationDelegationRequest = { confirmationDelegation: delegation }
    return this.http.put<unknown>(`${this.caseUrl(caseId)}/confirmation-delegation`, body)
  }
}
