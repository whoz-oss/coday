import { inject, Injectable } from '@angular/core'
import { Observable } from 'rxjs'
import { CaseAgentRoomApiService } from './case-agent-room-api.service'
import { CaseHandRaise, CaseInvitedAgent } from './case-agent-room.models'

/**
 * CaseAgentRoomStateService — what components use for the case "room" (the agents invited as silent observers, and the
 * hands they raise): a facade over [CaseAgentRoomApiService], following the two-layer pattern of the other state
 * services. Components never inject the API service.
 *
 * It holds no state of its own: the invited agents belong to a case, which the chat and the sharing panel each read
 * for themselves, and the raised hands arrive on the event stream the chat owns.
 */
@Injectable({ providedIn: 'root' })
export class CaseAgentRoomStateService {
  private readonly api = inject(CaseAgentRoomApiService)

  /** The agents invited into the case. */
  listAgents(caseId: string): Observable<CaseInvitedAgent[]> {
    return this.api.listAgents(caseId)
  }

  /** Replaces the invited agents (Case WRITE), and answers the new list. */
  updateAgents(caseId: string, agentNames: string[]): Observable<CaseInvitedAgent[]> {
    return this.api.updateAgents(caseId, agentNames)
  }

  /** The hands currently up, oldest first: the same list the event stream pushes. */
  listHandRaises(caseId: string): Observable<CaseHandRaise[]> {
    return this.api.listHandRaises(caseId)
  }

  /** Lowers a hand without hearing the agent (Case WRITE). */
  dismissHandRaise(caseId: string, agentName: string): Observable<void> {
    return this.api.dismissHandRaise(caseId, agentName)
  }

  /** Gives the floor to the agent that raised its hand (Case WRITE, not a guest): starts a normal agent turn. */
  yieldFloor(caseId: string, agentName: string): Observable<void> {
    return this.api.yieldFloor(caseId, agentName)
  }
}
