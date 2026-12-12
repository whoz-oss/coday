import { HttpClient, HttpParams } from '@angular/common/http'
import { Injectable, inject } from '@angular/core'
import { Observable } from 'rxjs'
import type { CaseGuestCandidate } from '../lib/model/case-guest-candidate'
import { Configuration } from '../lib/configuration'
import type { ExchangeFileEntry } from '../lib/model/exchange-file-entry'
import type { MemberItem } from '../lib/model/member-item'
import type { UserMembershipRole } from '../lib/model/user-membership-role'
import type {
  CaseMovePreview,
  CaseMoveRequest,
  CaseWithProject,
  ExchangeFileMovePreview,
  ExchangeFileMoveRequest,
  MyProjectItem,
  Project,
  ProjectCreateRequest,
  ProjectDeletionPreview,
  ProjectGuestInviteRequest,
  ProjectListItem,
  ProjectUpdateRequest,
} from './project-types'

/**
 * ProjectApiService: hand-written client of the project API (#2121), one method per route. Additive client kept outside
 * the generated files until the next OpenAPI regeneration, then replaced by the generated services.
 */
@Injectable({ providedIn: 'root' })
export class ProjectApiService {
  private readonly http = inject(HttpClient)
  private readonly config = inject(Configuration)

  private url(path: string): string {
    return `${this.config.basePath}${path}`
  }

  private static id(value: string): string {
    return encodeURIComponent(value)
  }

  // ── Projects ──
  /** Every project of a namespace, those the caller is not a member of included (Namespace READ). */
  listByNamespace(namespaceId: string): Observable<ProjectListItem[]> {
    return this.http.get<ProjectListItem[]>(this.url('/api/projects'), {
      params: new HttpParams().set('namespaceId', namespaceId),
    })
  }

  /** The projects the caller holds a direct relation on, in any namespace. */
  listMine(): Observable<MyProjectItem[]> {
    return this.http.get<MyProjectItem[]>(this.url('/api/projects/mine'))
  }

  getById(id: string): Observable<Project> {
    return this.http.get<Project>(this.url(`/api/projects/${ProjectApiService.id(id)}`))
  }

  create(body: ProjectCreateRequest): Observable<Project> {
    return this.http.post<Project>(this.url('/api/projects'), body)
  }

  update(id: string, body: ProjectUpdateRequest): Observable<Project> {
    return this.http.put<Project>(this.url(`/api/projects/${ProjectApiService.id(id)}`), body)
  }

  // ── Favorite, archive, delete ──
  /** Stars the project for the caller (Project READ). Idempotent. */
  star(id: string): Observable<void> {
    return this.http.put<void>(this.url(`/api/projects/${ProjectApiService.id(id)}/star`), null)
  }

  /** Removes the project from the caller's starred ones. Idempotent. */
  unstar(id: string): Observable<void> {
    return this.http.delete<void>(this.url(`/api/projects/${ProjectApiService.id(id)}/star`))
  }

  /** Moves the project to the Archives (Project WRITE). Idempotent. */
  archive(id: string): Observable<Project> {
    return this.http.post<Project>(this.url(`/api/projects/${ProjectApiService.id(id)}/archive`), null)
  }

  /** Brings the project back to the main list (Project WRITE). Idempotent. */
  unarchive(id: string): Observable<Project> {
    return this.http.post<Project>(this.url(`/api/projects/${ProjectApiService.id(id)}/unarchive`), null)
  }

  /** What deleting the project would remove (Project DELETE). Changes nothing. */
  deletionPreview(id: string): Observable<ProjectDeletionPreview> {
    return this.http.get<ProjectDeletionPreview>(this.url(`/api/projects/${ProjectApiService.id(id)}/deletion-preview`))
  }

  /** Deletes the project with its cases, members and files (Project DELETE). 409 while a case of it runs. */
  delete(id: string): Observable<void> {
    return this.http.delete<void>(this.url(`/api/projects/${ProjectApiService.id(id)}`))
  }

  // ── Members and guests ──
  getMembers(id: string): Observable<MemberItem[]> {
    return this.http.get<MemberItem[]>(this.url(`/api/projects/${ProjectApiService.id(id)}/members`))
  }

  updateMembers(id: string, body: UserMembershipRole[]): Observable<MemberItem[]> {
    return this.http.patch<MemberItem[]>(this.url(`/api/projects/${ProjectApiService.id(id)}/members`), body)
  }

  inviteGuest(id: string, body: ProjectGuestInviteRequest): Observable<MemberItem[]> {
    return this.http.post<MemberItem[]>(this.url(`/api/projects/${ProjectApiService.id(id)}/guests`), body)
  }

  searchGuestCandidates(id: string, query: string): Observable<CaseGuestCandidate[]> {
    return this.http.get<CaseGuestCandidate[]>(this.url(`/api/projects/${ProjectApiService.id(id)}/guest-candidates`), {
      params: new HttpParams().set('query', query),
    })
  }

  // ── Cases ──
  /** Every case of a project, sub-cases included, with the caller's meta. */
  listCases(projectId: string): Observable<CaseWithProject[]> {
    return this.http.get<CaseWithProject[]>(this.url(`/api/cases/by-project/${ProjectApiService.id(projectId)}`))
  }

  /** Creates a case; with `projectId` set, in that project. */
  createCaseInProject(body: CaseWithProject): Observable<CaseWithProject> {
    return this.http.post<CaseWithProject>(this.url('/api/cases'), body)
  }

  previewCaseMove(caseId: string, body: CaseMoveRequest): Observable<CaseMovePreview> {
    return this.http.post<CaseMovePreview>(this.url(`/api/cases/${ProjectApiService.id(caseId)}/move/preview`), body)
  }

  moveCase(caseId: string, body: CaseMoveRequest): Observable<CaseWithProject> {
    return this.http.post<CaseWithProject>(this.url(`/api/cases/${ProjectApiService.id(caseId)}/move`), body)
  }

  // ── Files ──
  previewFileMove(body: ExchangeFileMoveRequest): Observable<ExchangeFileMovePreview> {
    return this.http.post<ExchangeFileMovePreview>(this.url('/api/exchange/file-moves/preview'), body)
  }

  moveFile(body: ExchangeFileMoveRequest): Observable<ExchangeFileEntry> {
    return this.http.post<ExchangeFileEntry>(this.url('/api/exchange/file-moves'), body)
  }
}
