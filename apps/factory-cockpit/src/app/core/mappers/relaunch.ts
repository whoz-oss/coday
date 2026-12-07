import { asObject, getString } from './utils'
import { readControllerRequest } from './timeline'
import { namespaceOf, workflowIdOf } from './workflow'

export interface RelaunchContext {
  workflowId: string
  namespaceId: string
  workflowType?: string
  definitionVersion?: string
  ticket?: string
  title: string
  initialRequest?: string
}

export function mapSnapshotToRelaunchContext(snapshot: unknown): RelaunchContext {
  const obj = asObject(snapshot) ?? {}
  const projection = asObject(obj['projection']) ?? {}
  const instance = asObject(obj['instance'])
  const relations = asObject(obj['relations']) ?? asObject(instance?.['relations'])
  const initialRequest = readControllerRequest(obj, projection)?.text
  return {
    workflowId: workflowIdOf(snapshot) ?? '',
    namespaceId: namespaceOf(snapshot) ?? '',
    workflowType: getString(projection, 'workflowType') ?? getString(instance, 'workflowType'),
    definitionVersion: getString(obj, 'definitionVersion') ?? getString(instance, 'definitionVersion'),
    ticket: getString(instance, 'ticket') ?? getString(relations, 'ticket'),
    title: getString(projection, 'title') ?? '',
    ...(initialRequest?.trim() ? { initialRequest } : {}),
  }
}
