import { contentSecurityPolicy } from './content-security-policy'
import { parseTrustedImageHosts } from './trusted-image-hosts'
import { securityConfigFromEnv } from './security-headers'

const directivesOf = (policy: string): Record<string, string> =>
  Object.fromEntries(
    policy.split('; ').map((directive) => {
      const [name = '', ...values] = directive.split(' ')
      return [name, values.join(' ')]
    })
  )

describe('contentSecurityPolicy', () => {
  const policy = (overrides: Partial<Parameters<typeof contentSecurityPolicy>[0]> = {}) =>
    directivesOf(contentSecurityPolicy({ trustedImageHosts: [], development: false, ...overrides }))

  it('is the policy of the app, with nothing but self and the listed exceptions', () => {
    expect(policy()).toEqual({
      'default-src': "'self'",
      'script-src': "'self'",
      'style-src': "'self' 'unsafe-inline' https://fonts.googleapis.com",
      'font-src': "'self' https://fonts.gstatic.com",
      'img-src': "'self' data: blob: https://gravatar.com https://*.gravatar.com",
      'media-src': "'self' blob:",
      'connect-src': "'self'",
      'frame-src': "'self' blob:",
      'frame-ancestors': "'none'",
      'object-src': "'none'",
      'base-uri': "'self'",
      'form-action': "'self'",
    })
  })

  it('never allows inline or eval script, nor a remote one, in production', () => {
    const scripts = policy()['script-src']
    expect(scripts).toBe("'self'")
    expect(scripts).not.toContain('unsafe')
  })

  it('adds the trusted image hosts to img-src, after the avatars, without duplicates', () => {
    expect(policy({ trustedImageHosts: ['img.example.com', '*.cdn.example.com', 'img.example.com'] })['img-src']).toBe(
      "'self' data: blob: https://gravatar.com https://*.gravatar.com img.example.com *.cdn.example.com"
    )
  })

  it('adds only what the hot reload needs in development: eval and web sockets', () => {
    const production = policy()
    const development = policy({ development: true })
    expect(development['script-src']).toBe("'self' 'unsafe-eval'")
    expect(development['connect-src']).toBe("'self' ws:")
    const changed = Object.keys(production).filter((name) => production[name] !== development[name])
    expect(changed.sort()).toEqual(['connect-src', 'script-src'])
  })

  it('does not let the page be framed, nor load plugins', () => {
    expect(policy()['frame-ancestors']).toBe("'none'")
    expect(policy()['object-src']).toBe("'none'")
  })
})

describe('parseTrustedImageHosts', () => {
  it('reads exact hosts and `*.` suffixes, lower-cased, trimmed, without duplicates', () => {
    expect(parseTrustedImageHosts(' Img.Example.com , *.CDN.example.com,img.example.com,, ')).toEqual({
      hosts: ['img.example.com', '*.cdn.example.com'],
      rejected: [],
    })
  })

  it('trusts nothing when unset or empty', () => {
    expect(parseTrustedImageHosts(undefined)).toEqual({ hosts: [], rejected: [] })
    expect(parseTrustedImageHosts('')).toEqual({ hosts: [], rejected: [] })
  })

  it.each([
    ['a scheme', 'https://img.example.com'],
    ['a port', 'img.example.com:8443'],
    ['a path', 'img.example.com/a'],
    ['a bare wildcard', '*'],
    ['a top-level suffix', '*.com'],
    ['a wildcard inside', 'img.*.example.com'],
    ['a wildcard in a label', '*img.example.com'],
    ['a quote', "img.example.com'"],
    ['a semicolon, which would start another directive', 'a.example.com; script-src *'],
    ['a space, which would start another source', 'a.example.com b.example.com'],
    ['a leading hyphen', '-a.example.com'],
  ])('rejects %s, and reports it instead of widening the policy', (_label, entry) => {
    expect(parseTrustedImageHosts(`ok.example.com,${entry}`)).toEqual({
      hosts: ['ok.example.com'],
      rejected: [entry.toLowerCase()],
    })
  })
})

describe('securityConfigFromEnv', () => {
  it('is enforced, for production, with no trusted host, by default', () => {
    expect(securityConfigFromEnv({})).toEqual({
      trustedImageHosts: [],
      development: false,
      reportOnly: false,
      rejectedImageHosts: [],
    })
  })

  it('reads the trusted hosts, the report-only flag and the development mode', () => {
    expect(
      securityConfigFromEnv({
        CODAY_TRUSTED_IMAGE_HOSTS: 'img.example.com,*.cdn.example.com',
        CODAY_CSP_REPORT_ONLY: 'true',
        BUILD_ENV: 'development',
      })
    ).toEqual({
      trustedImageHosts: ['img.example.com', '*.cdn.example.com'],
      development: true,
      reportOnly: true,
      rejectedImageHosts: [],
    })
  })

  it.each([
    ['true', true],
    ['TRUE', true],
    ['1', true],
    ['false', false],
    ['0', false],
    ['yes', false],
    ['', false],
  ])('reads CODAY_CSP_REPORT_ONLY=%j as %s', (value, expected) => {
    expect(securityConfigFromEnv({ CODAY_CSP_REPORT_ONLY: value }).reportOnly).toBe(expected)
  })

  it('keeps the rejected entries, to be reported', () => {
    expect(
      securityConfigFromEnv({ CODAY_TRUSTED_IMAGE_HOSTS: 'ok.example.com,https://bad.example.com' })
    ).toMatchObject({
      trustedImageHosts: ['ok.example.com'],
      rejectedImageHosts: ['https://bad.example.com'],
    })
  })
})
