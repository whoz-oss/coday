import { NotificationAdminSecretState } from '@whoz-oss/agentos-api-client'
import { JsonSchemaObject } from '@whoz-oss/design-system'
import { formSchemaOf, initialFormValue, secretFieldsOf, toUpdateRequest } from './notification-channel-form'

describe('notification-channel-form', () => {
  const schema: JsonSchemaObject = {
    type: 'object',
    required: ['host', 'token'],
    properties: {
      host: { type: 'string', title: 'Host', description: 'The server.' },
      port: { type: 'integer', title: 'Port', default: 25 },
      token: { type: 'string', title: 'Token', writeOnly: true, description: 'API token.' },
    },
  }
  const secrets = (configured: boolean): NotificationAdminSecretState[] => [{ field: 'token', configured }]

  describe('secretFieldsOf', () => {
    it('lists the writeOnly properties', () => {
      expect(secretFieldsOf(schema)).toEqual(['token'])
      expect(secretFieldsOf(null)).toEqual([])
    })
  })

  describe('formSchemaOf', () => {
    it('makes a secret a password input that says a value is stored', () => {
      const property = formSchemaOf(schema, secrets(true))?.properties?.['token']

      expect(property?.format).toBe('password')
      expect(property?.description).toBe('API token. Stored. Leave empty to keep it.')
      expect(property?.['writeOnly']).toBeUndefined()
    })

    it('says a secret is not set when no value is stored', () => {
      expect(formSchemaOf(schema, secrets(false))?.properties?.['token']?.description).toBe('API token. Not set.')
    })

    it('leaves the other properties untouched, and the input schema unmodified', () => {
      const result = formSchemaOf(schema, secrets(true))

      expect(result?.properties?.['host']).toBe(schema.properties?.['host'])
      expect(result?.properties?.['port']?.default).toBe(25)
      expect(schema.properties?.['token']?.['writeOnly']).toBe(true)
    })

    it('returns null for a channel with nothing to configure', () => {
      expect(formSchemaOf(null, [])).toBeNull()
      expect(formSchemaOf({ type: 'object' }, [])).toBeNull()
    })
  })

  describe('initialFormValue', () => {
    it('copies the public values, and is empty for anything else', () => {
      const values = { host: 'smtp' }

      expect(initialFormValue(values)).toEqual(values)
      expect(initialFormValue(values)).not.toBe(values)
      expect(initialFormValue(null)).toEqual({})
      expect(initialFormValue([1])).toEqual({})
    })
  })

  describe('toUpdateRequest', () => {
    it('drops an empty secret, so that the stored one is kept, and keeps the other values', () => {
      expect(toUpdateRequest({ host: 'smtp', port: 25, token: '' }, ['token'], [])).toEqual({
        configuration: { host: 'smtp', port: 25 },
        clearSecrets: [],
      })
      expect(toUpdateRequest({ host: 'smtp', token: null }, ['token'], []).configuration).toEqual({ host: 'smtp' })
    })

    it('sends a secret the admin typed', () => {
      expect(toUpdateRequest({ host: 'smtp', token: 'new' }, ['token'], []).configuration).toEqual({
        host: 'smtp',
        token: 'new',
      })
    })

    it('names a secret to clear and never sends a value for it', () => {
      expect(toUpdateRequest({ host: 'smtp', token: 'typed' }, ['token'], ['token'])).toEqual({
        configuration: { host: 'smtp' },
        clearSecrets: ['token'],
      })
    })

    it('removes a non-secret field the admin emptied, keeps false and 0', () => {
      expect(toUpdateRequest({ host: '', port: 0, secure: false }, [], []).configuration).toEqual({
        port: 0,
        secure: false,
      })
    })

    it('copes with a form that has not emitted yet', () => {
      expect(toUpdateRequest(null, [], ['token'])).toEqual({ configuration: {}, clearSecrets: ['token'] })
    })
  })
})
