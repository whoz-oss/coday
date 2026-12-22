import { resolveUsername } from './resolve-username'

// An unsigned token, as anyone can forge it.
function forgedJwt(payload: object): string {
  const header = Buffer.from(JSON.stringify({ alg: 'none', typ: 'JWT' })).toString('base64url')
  const body = Buffer.from(JSON.stringify(payload)).toString('base64url')
  return `${header}.${body}.anything`
}

const NO_VERIFIER = { trustForwardedEmail: true }
const WITH_VERIFIER = { trustForwardedEmail: false }
const NOT_AUTHENTICATED = 'Authentication required but no valid identity header found.'

describe('resolveUsername', () => {
  describe('when auth is disabled', () => {
    it('returns the OS username regardless of headers', () => {
      const result = resolveUsername({}, false, NO_VERIFIER)
      // Just verify it returns a non-empty string (the actual OS user)
      expect(typeof result).toBe('string')
      expect(result.length).toBeGreaterThan(0)
    })
  })

  describe('when auth is enabled and a verifier is configured', () => {
    it('uses the verified email', () => {
      const headers = { 'x-forwarded-email': 'proxy-user@example.com' }
      expect(
        resolveUsername(headers, true, { verifiedEmail: 'verified@example.com', trustForwardedEmail: false })
      ).toBe('verified@example.com')
    })

    it('never reads x-forwarded-email, which any client can write', () => {
      const headers = { 'x-forwarded-email': 'victim@example.com' }
      expect(() => resolveUsername(headers, true, WITH_VERIFIER)).toThrow(NOT_AUTHENTICATED)
      expect(() => resolveUsername(headers, true, { verifiedEmail: null, trustForwardedEmail: false })).toThrow(
        NOT_AUTHENTICATED
      )
    })

    it('never reads the email of a raw Cf-Access-Jwt-Assertion header', () => {
      const headers = { 'cf-access-jwt-assertion': forgedJwt({ email: 'victim@example.com' }) }
      expect(() => resolveUsername(headers, true, WITH_VERIFIER)).toThrow(NOT_AUTHENTICATED)
    })

    it('never reads the email of a raw Authorization bearer', () => {
      const headers = { authorization: `Bearer ${forgedJwt({ email: 'victim@example.com' })}` }
      expect(() => resolveUsername(headers, true, WITH_VERIFIER)).toThrow(NOT_AUTHENTICATED)
    })
  })

  describe('when auth is enabled and no verifier is configured', () => {
    it('uses x-forwarded-email', () => {
      const headers = { 'x-forwarded-email': 'proxy-user@example.com' }
      expect(resolveUsername(headers, true, NO_VERIFIER)).toBe('proxy-user@example.com')
      expect(resolveUsername(headers, true, { verifiedEmail: null, trustForwardedEmail: true })).toBe(
        'proxy-user@example.com'
      )
    })

    it('prefers a verified email over x-forwarded-email', () => {
      const headers = { 'x-forwarded-email': 'proxy-user@example.com' }
      expect(resolveUsername(headers, true, { verifiedEmail: 'verified@example.com', trustForwardedEmail: true })).toBe(
        'verified@example.com'
      )
    })

    it('never reads the email of a raw Cf-Access-Jwt-Assertion header', () => {
      const headers = {
        'cf-access-jwt-assertion': forgedJwt({ email: 'victim@example.com' }),
        'x-forwarded-email': 'proxy-user@example.com',
      }
      expect(resolveUsername(headers, true, NO_VERIFIER)).toBe('proxy-user@example.com')
    })

    it('throws when a raw Cf-Access-Jwt-Assertion header is the only identity', () => {
      const headers = { 'cf-access-jwt-assertion': forgedJwt({ email: 'victim@example.com' }) }
      expect(() => resolveUsername(headers, true, NO_VERIFIER)).toThrow(NOT_AUTHENTICATED)
    })

    it('throws when no header provides a valid identity', () => {
      expect(() => resolveUsername({}, true, NO_VERIFIER)).toThrow(NOT_AUTHENTICATED)
    })

    it('ignores an x-forwarded-email given several times', () => {
      expect(() =>
        resolveUsername({ 'x-forwarded-email': ['a@example.com', 'b@example.com'] }, true, NO_VERIFIER)
      ).toThrow(NOT_AUTHENTICATED)
    })
  })
})
