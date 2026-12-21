import { resolveUsername } from './resolve-username'

// An unsigned token, as anyone can forge it.
function forgedJwt(payload: object): string {
  const header = Buffer.from(JSON.stringify({ alg: 'none', typ: 'JWT' })).toString('base64url')
  const body = Buffer.from(JSON.stringify(payload)).toString('base64url')
  return `${header}.${body}.anything`
}

describe('resolveUsername', () => {
  describe('when auth is disabled', () => {
    it('returns the OS username regardless of headers', () => {
      const result = resolveUsername({}, false)
      // Just verify it returns a non-empty string (the actual OS user)
      expect(typeof result).toBe('string')
      expect(result.length).toBeGreaterThan(0)
    })
  })

  describe('when auth is enabled', () => {
    it('uses the verified Cloudflare Access email first', () => {
      const headers = { 'x-forwarded-email': 'proxy-user@example.com' }
      expect(resolveUsername(headers, true, 'cf-user@example.com')).toBe('cf-user@example.com')
    })

    it('uses x-forwarded-email when there is no verified Cloudflare Access email', () => {
      const headers = { 'x-forwarded-email': 'proxy-user@example.com' }
      expect(resolveUsername(headers, true)).toBe('proxy-user@example.com')
      expect(resolveUsername(headers, true, null)).toBe('proxy-user@example.com')
    })

    it('never reads the email of a raw Cf-Access-Jwt-Assertion header', () => {
      const headers = {
        'cf-access-jwt-assertion': forgedJwt({ email: 'victim@example.com' }),
        'x-forwarded-email': 'proxy-user@example.com',
      }
      expect(resolveUsername(headers, true)).toBe('proxy-user@example.com')
    })

    it('throws when a raw Cf-Access-Jwt-Assertion header is the only identity', () => {
      const headers = { 'cf-access-jwt-assertion': forgedJwt({ email: 'victim@example.com' }) }
      expect(() => resolveUsername(headers, true)).toThrow(
        'Authentication required but no valid identity header found.'
      )
    })

    it('throws when no header provides a valid identity', () => {
      expect(() => resolveUsername({}, true)).toThrow('Authentication required but no valid identity header found.')
    })

    it('ignores an x-forwarded-email given several times', () => {
      expect(() => resolveUsername({ 'x-forwarded-email': ['a@example.com', 'b@example.com'] }, true)).toThrow(
        'Authentication required but no valid identity header found.'
      )
    })
  })
})
