import { computed, inject, Injectable, Signal } from '@angular/core'
import { toSignal } from '@angular/core/rxjs-interop'
import {
  ConfigFile,
  ConfigFileControllerService,
  ConfigFileDiff,
  ConfigFileKindEnum,
  ConfigFileWriteResult,
} from '@whoz-oss/agentos-api-client'
import { catchError, Observable, of, switchMap } from 'rxjs'

export type ConfigFileKind = ConfigFileKindEnum

/**
 * Which configs of a namespace come from the files of its configPath, which database copies mask those
 * files, and the actions on such a copy: write it to its file, or discard it (#1673).
 */
@Injectable({ providedIn: 'root' })
export class ConfigFilesService {
  private readonly api = inject(ConfigFileControllerService)

  /** The config files of a namespace, of one kind. Empty when they cannot be read: a failure only hides the tags. */
  list(namespaceId: string, kind: ConfigFileKind): Observable<ConfigFile[]> {
    return this.api.listConfigFiles(namespaceId, kind).pipe(catchError(() => of([] as ConfigFile[])))
  }

  /** A database copy and the file it masks, both in the file format. */
  diff(kind: ConfigFileKind, id: string): Observable<ConfigFileDiff> {
    switch (kind) {
      case ConfigFileKindEnum.AGENT:
        return this.api.agentConfigFileDiff(id)
      case ConfigFileKindEnum.INTEGRATION:
        return this.api.integrationConfigFileDiff(id)
      case ConfigFileKindEnum.SKILL:
        return this.api.skillFileDiffConfigFile(id)
      case ConfigFileKindEnum.PROMPT:
        return this.api.promptFileDiffConfigFile(id)
    }
  }

  /** Writes the copy to its file, refused if the file or the copy changed since the diff of [expectedHash]. */
  writeToFile(kind: ConfigFileKind, id: string, expectedHash: string): Observable<ConfigFileWriteResult> {
    const request = { expectedHash }
    switch (kind) {
      case ConfigFileKindEnum.AGENT:
        return this.api.agentConfigWriteToFileConfigFile(id, request)
      case ConfigFileKindEnum.INTEGRATION:
        return this.api.integrationConfigWriteToFileConfigFile(id, request)
      case ConfigFileKindEnum.SKILL:
        return this.api.skillWriteToFileConfigFile(id, request)
      case ConfigFileKindEnum.PROMPT:
        return this.api.promptWriteToFileConfigFile(id, request)
    }
  }

  /** Deletes the copy without writing anything: AgentOS reads its file again. */
  discard(kind: ConfigFileKind, id: string): Observable<ConfigFileWriteResult> {
    switch (kind) {
      case ConfigFileKindEnum.AGENT:
        return this.api.agentConfigDiscardCopyConfigFile(id)
      case ConfigFileKindEnum.INTEGRATION:
        return this.api.integrationConfigDiscardCopyConfigFile(id)
      case ConfigFileKindEnum.SKILL:
        return this.api.skillDiscardCopyConfigFile(id)
      case ConfigFileKindEnum.PROMPT:
        return this.api.promptDiscardCopyConfigFile(id)
    }
  }
}

/** The config files of one kind of a namespace, as a list needs them. */
export interface ConfigFileStatuses {
  /** The entry of the config a list shows under [id], if a file defines that config. */
  of(id: string | undefined): ConfigFile | undefined
  /** True when the namespace has at least one file of this kind: its other configs of the kind live only in the database. */
  readonly any: Signal<boolean>
}

/**
 * Loads the config files of [kind] of [namespaceId], again each time [reload$] emits.
 * Must run in an injection context, like a field initializer.
 */
export function injectConfigFileStatuses(
  namespaceId: string | undefined,
  kind: ConfigFileKind,
  reload$: Observable<unknown> = of(undefined)
): ConfigFileStatuses {
  const service = inject(ConfigFilesService)
  const files = toSignal(reload$.pipe(switchMap(() => (namespaceId ? service.list(namespaceId, kind) : of([])))), {
    initialValue: [] as ConfigFile[],
  })
  const byId = computed(() => new Map(files().map((file) => [file.configId, file])))
  return {
    of: (id) => (id ? byId().get(id) : undefined),
    any: computed(() => files().length > 0),
  }
}

/** The entry of the config [configId] in the config files of [namespaceId], if a file defines it. */
export function injectConfigFile(
  namespaceId: string | undefined,
  kind: ConfigFileKind,
  configId: string | undefined
): Signal<ConfigFile | undefined> {
  const statuses = injectConfigFileStatuses(configId ? namespaceId : undefined, kind)
  return computed(() => statuses.of(configId))
}
