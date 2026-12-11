import type { Case } from '../lib/model/case'
import { ExchangeFileEntryScopeEnum } from '../lib/model/exchange-file-entry'
import type { MemberItem } from '../lib/model/member-item'

/**
 * Hand-written types of the project API (#2121), mirroring the OpenAPI schemas of agentos/openapi/agentos-openapi.yaml.
 * Kept outside the generated files until the generated client is regenerated (follow-up ticket): then these types,
 * ProjectApiService and ProjectExchangeApiService are replaced by the generated ones.
 */

/** Scope value of the project files. The generated ExchangeFileEntryScopeEnum only knows CASE and NAMESPACE. */
export const PROJECT_SCOPE = 'PROJECT' as const

/** Any scope of the file exchange: the generated ones, and PROJECT. */
export type ExchangeScopeValue = ExchangeFileEntryScopeEnum | typeof PROJECT_SCOPE

export type ProjectRole = 'ADMIN' | 'MEMBER'

/**
 * Who can see that a project exists: PUBLIC, every member of the namespace; PRIVATE, only its members, the namespace
 * admins and the super-admins. It never changes who reads the content. Mirrors the SDK enum ProjectVisibility.
 */
export type ProjectVisibility = 'PUBLIC' | 'PRIVATE'

/** A project, with the caller's rights on it. */
export interface Project {
  id: string
  namespaceId: string
  name: string
  description?: string | null
  /** Always sent by the backend; optional here so that a client-built item without it reads as PUBLIC. */
  visibility?: ProjectVisibility
  created?: string
  modified?: string
  /** The caller's effective role: ADMIN (project admin, namespace admin or super-admin), MEMBER or none. */
  role?: ProjectRole | null
  /** True when the caller is a guest of the project: a member with no role on the namespace. */
  guest: boolean
  /** True when the caller can create cases and write files in the project. */
  canContribute: boolean
  /** True when the caller can edit the project and manage its members. */
  canAdminister: boolean
}

/** What a namespace member sees of a project they can see (a private one is listed only to those who can see it). */
export interface ProjectListItem {
  id: string
  namespaceId: string
  name: string
  description?: string | null
  /** Always sent by the backend; absent reads as PUBLIC. */
  visibility?: ProjectVisibility
  role?: ProjectRole | null
  /** True when the caller can read the content of the project. */
  accessible: boolean
  /** Last modification of a case of the project; null or absent when it has none, or when the caller cannot read it. */
  lastActivityAt?: string | null
}

/** A project of the caller, any namespace (entry point of the guests). */
export interface MyProjectItem {
  id: string
  namespaceId: string
  namespaceName: string
  name: string
  description?: string | null
  /** Always sent by the backend; absent reads as PUBLIC. */
  visibility?: ProjectVisibility
  role: ProjectRole
  guest: boolean
}

export interface ProjectCreateRequest {
  namespaceId: string
  name: string
  description?: string | null
  /** PUBLIC when absent. */
  visibility?: ProjectVisibility
}

export interface ProjectUpdateRequest {
  name: string
  description?: string | null
  /** When absent the current visibility is kept. */
  visibility?: ProjectVisibility
}

export interface ProjectGuestInviteRequest {
  /** External id of the user to invite, usually their email. */
  externalId: string
  /** Must be true: the caller acknowledges that the guest reads every case and file of the project. */
  acknowledgedRisk: boolean
}

/** A case with its project: the generated Case has no projectId until the client is regenerated. */
export type CaseWithProject = Case & { projectId?: string | null }

export interface CaseMoveRequest {
  /** Destination project, or null for the namespace level. */
  targetProjectId: string | null
}

export interface CaseMovePreview {
  sourceProjectId?: string | null
  targetProjectId?: string | null
  warnings: string[]
  losingAccess: MemberItem[]
  keptAsCaseGuests: MemberItem[]
}

export interface ExchangeLocation {
  scope: 'NAMESPACE' | 'PROJECT'
  /** The namespace id for NAMESPACE, the project id for PROJECT. */
  ownerId: string
  /** Path in the scope. May be blank on the target: the source path is then kept. */
  path: string
}

export interface ExchangeFileMoveRequest {
  source: ExchangeLocation
  target: ExchangeLocation
}

export interface ReferencingCase {
  id: string
  title: string
  projectId?: string | null
}

export interface ExchangeFileMovePreview {
  referencingCases: ReferencingCase[]
  referencingCaseCount: number
  /** True when more cases reference the file than the ones listed. */
  truncated: boolean
}
