import { HttpClient } from '@angular/common/http'
import { inject, Injectable } from '@angular/core'
import { Case, Configuration } from '@whoz-oss/agentos-api-client'
import { Observable } from 'rxjs'

/** The body of `POST /api/cases/{id}/continue`. */
export interface ContinueCaseRequest {
  /** The namespace the conversation is continued in. */
  targetNamespaceId: string
  /**
   * The id of the case to create, chosen by the client: sending the same one again returns the case already created
   * instead of creating another, which is what makes a retry or a double click safe.
   */
  caseId: string
  /**
   * Whether the files of the case are copied to the new one (never its Git workspace). The server defaults to false;
   * the UI always says it.
   */
  includeFiles: boolean
}

/**
 * CaseContinuationApiService — the HTTP layer of "Continue in...": one method per endpoint, no state. Components go
 * through [CaseStateService]. Hand-written: the generated client is not regenerated for this endpoint.
 */
@Injectable({ providedIn: 'root' })
export class CaseContinuationApiService {
  private readonly http = inject(HttpClient)
  private readonly config = inject(Configuration)

  /** POST /api/cases/{caseId}/continue: creates a new case in another namespace; the source is not modified. */
  continueCase(caseId: string, body: ContinueCaseRequest): Observable<Case> {
    return this.http.post<Case>(`${this.config.basePath}/api/cases/${caseId}/continue`, body)
  }
}
