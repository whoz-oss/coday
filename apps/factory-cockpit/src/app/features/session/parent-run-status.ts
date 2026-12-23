import { DsStatusTone } from '@whoz-oss/design-system'

/**
 * Tone of the parent run status pill. Completed is success, failed is failed, the two waiting-for-a-human statuses wait,
 * and anything else (running, or a status this page does not know yet) reads as running.
 */
export function parentRunStatusTone(status: string): DsStatusTone {
  switch (status) {
    case 'completed':
      return 'success'
    case 'failed':
      return 'failed'
    case 'waiting_human':
    case 'waiting_human_escalation':
      return 'waiting'
    default:
      return 'running'
  }
}
