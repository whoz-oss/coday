import { HttpClient } from '@angular/common/http'
import { inject, Injectable } from '@angular/core'
import { Configuration } from '@whoz-oss/agentos-api-client'
import { Observable } from 'rxjs'
import { CaseHandRaise, CaseInvitedAgent, UpdateCaseAgentsRequest } from './case-agent-room.models'

/**
 * CaseAgentRoomApiService — the HTTP layer of the case "room": one method per endpoint, no state. Components go
 * through [CaseAgentRoomStateService].
 *
 * Like [SideQuestionApiService], it goes through `HttpClient` and the base path of `Configuration` because these
 * endpoints are not in the generated client (`libs/agentos-api-client/src/lib` is never edited by hand).
 *
 * The live list of raised hands is not read here but pushed on the `case-hand-raises` frame of the event stream;
 * [listHandRaises] is the same list on demand.
 */
@Injectable({ providedIn: 'root' })
export class CaseAgentRoomApiService {
  private readonly http = inject(HttpClient)
  private readonly config = inject(Configuration)

  private caseUrl(caseId: string): string {
    return `${this.config.basePath}/api/cases/${caseId}`
  }

  private handUrl(caseId: string, agentName: string): string {
    return `${this.caseUrl(caseId)}/hand-raises/${encodeURIComponent(agentName)}`
  }

  /** GET /api/cases/{caseId}/agents: the agents invited into the case. */
  listAgents(caseId: string): Observable<CaseInvitedAgent[]> {
    return this.http.get<CaseInvitedAgent[]>(`${this.caseUrl(caseId)}/agents`)
  }

  /**
   * PUT /api/cases/{caseId}/agents: replaces the invited agents, and answers the new list. 400 (with a message) when an
   * agent is not available or more than {@link MAX_INVITED_AGENTS} are given, 403 when the caller may not.
   */
  updateAgents(caseId: string, agentNames: string[]): Observable<CaseInvitedAgent[]> {
    const body: UpdateCaseAgentsRequest = { agentNames }
    return this.http.put<CaseInvitedAgent[]>(`${this.caseUrl(caseId)}/agents`, body)
  }

  /** GET /api/cases/{caseId}/hand-raises: the hands currently up, oldest first. */
  listHandRaises(caseId: string): Observable<CaseHandRaise[]> {
    return this.http.get<CaseHandRaise[]>(`${this.caseUrl(caseId)}/hand-raises`)
  }

  /** DELETE /api/cases/{caseId}/hand-raises/{agentName}: lowers the hand and remembers it was dismissed (204). */
  dismissHandRaise(caseId: string, agentName: string): Observable<void> {
    return this.http.delete<void>(this.handUrl(caseId, agentName))
  }

  /**
   * POST /api/cases/{caseId}/hand-raises/{agentName}/yield-floor: starts an agent turn under the caller's identity on
   * the point the agent raised (202). 403 for a guest or a read-only member, 409 when a turn is already active or the hand is no longer up:
   * the hand then stays up.
   */
  yieldFloor(caseId: string, agentName: string): Observable<void> {
    return this.http.post<void>(`${this.handUrl(caseId, agentName)}/yield-floor`, {})
  }
}
