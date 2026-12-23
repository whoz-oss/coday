import { CaseStatusEventStatusEnum, CaseWorkspaceViewStatusEnum } from '@whoz-oss/agentos-api-client'
import { DsStatusTone } from '@whoz-oss/design-system'
import { DelegationStatus } from '../components/delegation/models/delegation.models'

/**
 * Business status -> `ds-status` tone, one typed table per status family. The design system knows tones only: what a
 * status means stays here, and a new enum value does not compile until it has its tone.
 */

/** Status of a case (the drawer tooltip). */
export const CASE_STATUS_TONES: Record<CaseStatusEventStatusEnum, DsStatusTone> = {
  [CaseStatusEventStatusEnum.CREATED]: 'neutral',
  [CaseStatusEventStatusEnum.PENDING]: 'paused',
  [CaseStatusEventStatusEnum.RUNNING]: 'running',
  [CaseStatusEventStatusEnum.IDLE]: 'neutral',
  [CaseStatusEventStatusEnum.KILLED]: 'neutral',
  [CaseStatusEventStatusEnum.ERROR]: 'failed',
}

/** Lifecycle of a case workspace (the worktree of the Files drawer). */
export const WORKSPACE_STATUS_TONES: Record<CaseWorkspaceViewStatusEnum, DsStatusTone> = {
  [CaseWorkspaceViewStatusEnum.REQUESTED]: 'paused',
  [CaseWorkspaceViewStatusEnum.PREPARING]: 'paused',
  [CaseWorkspaceViewStatusEnum.READY]: 'neutral',
  [CaseWorkspaceViewStatusEnum.FAILED]: 'failed',
  [CaseWorkspaceViewStatusEnum.DELETING]: 'neutral',
  [CaseWorkspaceViewStatusEnum.REMOVED]: 'neutral',
}

/** Outcome of a delegation (the delegation card). */
export const DELEGATION_STATUS_TONES: Record<DelegationStatus, DsStatusTone> = {
  WORKING: 'running',
  WAITING_USER: 'waiting',
  SUCCESS: 'success',
  ERROR: 'failed',
  TIMEOUT: 'failed',
  KILLED: 'neutral',
}

/** Tone of a case status; a value the table does not know reads as neutral. */
export function caseStatusTone(status: string): DsStatusTone {
  return (CASE_STATUS_TONES as Record<string, DsStatusTone | undefined>)[status] ?? 'neutral'
}

/** Tone of a workspace status; no status (not equipped) or an unknown value reads as neutral. */
export function workspaceStatusTone(status: string | null | undefined): DsStatusTone {
  if (!status) return 'neutral'
  return (WORKSPACE_STATUS_TONES as Record<string, DsStatusTone | undefined>)[status] ?? 'neutral'
}
