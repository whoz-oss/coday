import { CaseStatusEventStatusEnum, CaseWorkspaceViewStatusEnum } from '@whoz-oss/agentos-api-client'
import { DsStatusTone } from '@whoz-oss/design-system'
import { DelegationStatus } from '../components/delegation/models/delegation.models'
import {
  caseStatusTone,
  CASE_STATUS_TONES,
  DELEGATION_STATUS_TONES,
  workspaceStatusTone,
  WORKSPACE_STATUS_TONES,
} from './status-tones'

const CASE: Record<CaseStatusEventStatusEnum, DsStatusTone> = {
  CREATED: 'neutral',
  PENDING: 'paused',
  RUNNING: 'running',
  IDLE: 'neutral',
  KILLED: 'neutral',
  ERROR: 'failed',
}

const WORKSPACE: Record<CaseWorkspaceViewStatusEnum, DsStatusTone> = {
  REQUESTED: 'paused',
  PREPARING: 'paused',
  READY: 'neutral',
  FAILED: 'failed',
  DELETING: 'neutral',
  REMOVED: 'neutral',
}

const DELEGATION: Record<DelegationStatus, DsStatusTone> = {
  WORKING: 'running',
  WAITING_USER: 'waiting',
  SUCCESS: 'success',
  ERROR: 'failed',
  TIMEOUT: 'failed',
  KILLED: 'neutral',
}

describe('status tones', () => {
  describe('case status', () => {
    it.each(Object.values(CaseStatusEventStatusEnum))('maps %s to its tone', (status) => {
      expect(CASE_STATUS_TONES[status]).toBe(CASE[status])
      expect(caseStatusTone(status)).toBe(CASE[status])
    })

    it('reads an unknown status as neutral', () => {
      expect(caseStatusTone('UNKNOWN')).toBe('neutral')
    })
  })

  describe('workspace status', () => {
    it.each(Object.values(CaseWorkspaceViewStatusEnum))('maps %s to its tone', (status) => {
      expect(WORKSPACE_STATUS_TONES[status]).toBe(WORKSPACE[status])
      expect(workspaceStatusTone(status)).toBe(WORKSPACE[status])
    })

    it.each([undefined, null, '', 'UNKNOWN'])('reads %p as neutral', (status) => {
      expect(workspaceStatusTone(status)).toBe('neutral')
    })
  })

  describe('delegation status', () => {
    it.each(Object.keys(DELEGATION) as DelegationStatus[])('maps %s to its tone', (status) => {
      expect(DELEGATION_STATUS_TONES[status]).toBe(DELEGATION[status])
    })

    it('covers exactly the six delegation statuses', () => {
      expect(Object.keys(DELEGATION_STATUS_TONES).sort()).toEqual(Object.keys(DELEGATION).sort())
    })
  })
})
