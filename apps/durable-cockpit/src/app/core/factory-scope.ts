import { WatchActions } from './models'

/** A watch of Factory executions stored before scopes existed (no scope, or the explicit single-namespace one): it reads ONE namespace and never more. */
export function isLegacyFactoryActions(actions: Pick<WatchActions, 'factoryScope'> | undefined): boolean {
  return !actions?.factoryScope || actions.factoryScope === 'NAMESPACE'
}

/**
 * The scope part of the actions a Factory executions watch sends. A legacy watch keeps exactly what it had (its namespace, no scope: nothing is
 * broadened by an edit). A new one reads every workstream its owner may read, or only the one named in the optional filter. Never a URL, never a
 * namespace typed by the user: which namespaces are read is decided by the server for the owner.
 */
export function factoryScopeInput(opts: {
  legacy: boolean
  workstream: string
  legacyNamespaceId: string
}): Pick<WatchActions, 'factoryScope' | 'factoryWorkstream' | 'factoryNamespaceId'> {
  if (opts.legacy) {
    const namespace = opts.legacyNamespaceId.trim()
    return namespace ? { factoryNamespaceId: namespace } : {}
  }
  const workstream = opts.workstream.trim()
  return workstream ? { factoryScope: 'WORKSTREAM', factoryWorkstream: workstream } : { factoryScope: 'ALL' }
}

/** What a Factory executions watch reads, in words. */
export function factoryScopeText(actions: WatchActions, watchNamespaceId: string): string {
  if (isLegacyFactoryActions(actions)) {
    return `Only the Factory namespace ${actions.factoryNamespaceId || watchNamespaceId} (watch stored before workstream scopes existed: it never reads more)`
  }
  if (actions.factoryScope === 'WORKSTREAM') {
    return `Only the Factory workstream "${actions.factoryWorkstream ?? '?'}", if its owner may read it`
  }
  return 'Every Factory workstream its owner may read (the server decides it for each one, at every sweep)'
}
