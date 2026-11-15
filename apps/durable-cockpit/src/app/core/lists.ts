import { WorkflowTypeOption } from './models'

/** One item per line or comma separated → trimmed, non-empty list. */
export function splitList(text: string | null | undefined, separator: RegExp = /[\n,]/): string[] {
  return (text ?? '')
    .split(separator)
    .map((s) => s.trim())
    .filter((s) => s.length > 0)
}

/** One entry of the workflow type select: `id` is what the watch stores (`bug-fix`, or `accessibility-ticket@1.3.0`). */
export interface WorkflowChoice {
  id: string
  label: string
}

/**
 * The select entries for the workflow definitions registered in Factory. A type with a single version is offered by its bare type
 * (Factory resolves it); a type with several versions is offered once per version as `type@version`, since Factory refuses a bare
 * type that is ambiguous. Sorted by type, newest version first.
 */
export function workflowChoices(options: WorkflowTypeOption[]): WorkflowChoice[] {
  const versions = new Map<string, number>()
  for (const o of options) versions.set(o.workflowType, (versions.get(o.workflowType) ?? 0) + 1)
  return options.map((o) => {
    const single = versions.get(o.workflowType) === 1
    const title = o.title ? ` — ${o.title}` : ''
    return single
      ? { id: o.workflowType, label: `${o.workflowType} (${o.version})${title}` }
      : { id: `${o.workflowType}@${o.version}`, label: `${o.workflowType}@${o.version}${title}` }
  })
}

/**
 * The value of a select field when its list does not offer it (a watch stored with a namespace the user cannot list...):
 * the field adds it as an extra option so the value is never lost. Null when blank or listed.
 */
export function unlisted(value: string, options: { id: string }[]): string | null {
  const trimmed = value.trim()
  return trimmed && !options.some((o) => o.id === trimmed) ? trimmed : null
}
