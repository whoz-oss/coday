import { buildCsp, contentSecurityPolicy, cspHeaderName, cspOptionsFromEnv } from './content-security-policy'

describe('content security policy', () => {
  it('restricts what an exfiltration goes through: images, media, fetch, frames, objects, base, forms', () => {
    const csp = buildCsp({ development: false })
    expect(csp).toContain("img-src 'self' data: blob: https://gravatar.com")
    expect(csp).toContain("media-src 'self' blob:")
    expect(csp).toContain("connect-src 'self';")
    expect(csp).toContain("frame-src 'self' blob:")
    expect(csp).toContain("object-src 'none'")
    expect(csp).toContain("base-uri 'self'")
    expect(csp).toContain("form-action 'self'")
  })

  it('leaves scripts, styles and fonts alone (Angular, inline styles, Google Fonts)', () => {
    const csp = buildCsp({ development: false })
    for (const directive of ['default-src', 'script-src', 'style-src', 'font-src']) expect(csp).not.toContain(directive)
  })

  it('lets the HMR WebSocket through in development only', () => {
    expect(buildCsp({ development: true })).toContain("connect-src 'self' ws: wss:")
    expect(buildCsp({ development: false })).not.toContain('ws:')
  })

  it('is Report-Only unless CODAY_CSP_ENFORCE=true', () => {
    expect(cspHeaderName(cspOptionsFromEnv({}))).toBe('Content-Security-Policy-Report-Only')
    expect(cspHeaderName(cspOptionsFromEnv({ CODAY_CSP_ENFORCE: '1' }))).toBe('Content-Security-Policy-Report-Only')
    expect(cspHeaderName(cspOptionsFromEnv({ CODAY_CSP_ENFORCE: 'true' }))).toBe('Content-Security-Policy')
    expect(cspOptionsFromEnv({ BUILD_ENV: 'development' }).development).toBe(true)
  })

  it('sets the header and hands over to the next middleware', () => {
    const setHeader = jest.fn()
    const next = jest.fn()
    contentSecurityPolicy({ enforce: true, development: false })({} as never, { setHeader } as never, next)
    expect(setHeader).toHaveBeenCalledWith('Content-Security-Policy', buildCsp({ development: false }))
    expect(next).toHaveBeenCalled()
  })
})
