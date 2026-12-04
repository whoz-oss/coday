import { NotificationAdminSecretState } from '@whoz-oss/agentos-api-client'
import { JsonSchemaObject } from '@whoz-oss/design-system'

/** What the form of a channel hands to the update request. */
export interface ChannelUpdateBody {
  configuration: Record<string, unknown>
  clearSecrets: string[]
}

/** The names of the secret (`writeOnly`) properties of a channel schema. */
export function secretFieldsOf(schema: JsonSchemaObject | null | undefined): string[] {
  return Object.entries(schema?.properties ?? {})
    .filter(([, property]) => property['writeOnly'] === true)
    .map(([name]) => name)
}

/**
 * The schema the generated form renders: a secret is a password input that says whether a value is stored, and carries
 * nothing else of a secret (no default, no `writeOnly` the form does not know). Non-secret properties are untouched.
 * Returns null when the channel has nothing to configure.
 */
export function formSchemaOf(
  schema: JsonSchemaObject | null | undefined,
  secrets: readonly NotificationAdminSecretState[]
): JsonSchemaObject | null {
  if (!schema?.properties) return null
  const configured = new Set(secrets.filter((secret) => secret.configured).map((secret) => secret.field))
  const properties: Record<string, JsonSchemaObject> = {}
  for (const [name, property] of Object.entries(schema.properties)) {
    if (property['writeOnly'] !== true) {
      properties[name] = property
      continue
    }
    const { writeOnly, default: _default, ...rest } = property
    const hint = configured.has(name) ? 'Stored. Leave empty to keep it.' : 'Not set.'
    properties[name] = {
      ...rest,
      format: 'password',
      description: [property.description, hint].filter(Boolean).join(' '),
    }
  }
  return { ...schema, properties }
}

/** The values the form starts with: the stored public values. A secret always starts empty. */
export function initialFormValue(values: unknown): Record<string, unknown> {
  return values && typeof values === 'object' && !Array.isArray(values)
    ? { ...(values as Record<string, unknown>) }
    : {}
}

/**
 * The body of an update. An empty value is not sent, so that a field the admin emptied is removed and a secret the admin
 * did not type is kept; a secret the admin chose to clear is named in `clearSecrets` and never sent.
 */
export function toUpdateRequest(
  formValue: Record<string, unknown> | null,
  secretFields: readonly string[],
  clearSecrets: readonly string[]
): ChannelUpdateBody {
  const configuration: Record<string, unknown> = {}
  for (const [name, value] of Object.entries(formValue ?? {})) {
    const empty = value === null || value === undefined || value === ''
    const clearing = secretFields.includes(name) && clearSecrets.includes(name)
    if (!empty && !clearing) configuration[name] = value
  }
  return { configuration, clearSecrets: [...clearSecrets] }
}
