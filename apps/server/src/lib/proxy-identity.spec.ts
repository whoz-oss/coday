import { applyProxyIdentity, decideProxyIdentity } from './proxy-identity'

describe('decideProxyIdentity', () => {
  it('sets the resolved user when auth is enabled', () => {
    const result = decideProxyIdentity({ authEnabled: true, resolveUser: () => 'alice@example.com' })
    expect(result).toEqual({ action: 'set', value: 'alice@example.com' })
  })

  it('prefers the resolved user over the env var when auth is enabled', () => {
    const result = decideProxyIdentity({
      authEnabled: true,
      envUserId: 'service-account',
      resolveUser: () => 'alice@example.com',
    })
    expect(result).toEqual({ action: 'set', value: 'alice@example.com' })
  })

  it('removes any client-supplied identity when auth is enabled but resolution fails', () => {
    const result = decideProxyIdentity({
      authEnabled: true,
      envUserId: 'service-account',
      resolveUser: () => {
        throw new Error('no identity')
      },
    })
    expect(result).toEqual({ action: 'remove' })
  })

  it('uses the env var when auth is disabled', () => {
    const result = decideProxyIdentity({
      authEnabled: false,
      envUserId: 'service-account',
      resolveUser: () => 'os-user',
    })
    expect(result).toEqual({ action: 'set', value: 'service-account' })
  })

  it('sends no identity when auth is disabled and no env var is set', () => {
    const result = decideProxyIdentity({ authEnabled: false, resolveUser: () => 'os-user' })
    expect(result).toEqual({ action: 'remove' })
  })
})

describe('applyProxyIdentity', () => {
  const makeReq = () => ({ setHeader: jest.fn(), removeHeader: jest.fn() })
  const clientHeaders = ['x-external-user-id', 'x-forwarded-email', 'cf-access-jwt-assertion', 'x-gateway-token']

  it('drops every client identity header, then sets x-external-user-id and the gateway token', () => {
    const req = makeReq()
    applyProxyIdentity(req, { action: 'set', value: 'alice@example.com' }, 'gateway-secret')
    for (const header of clientHeaders) expect(req.removeHeader).toHaveBeenCalledWith(header)
    expect(req.setHeader).toHaveBeenCalledWith('x-external-user-id', 'alice@example.com')
    expect(req.setHeader).toHaveBeenCalledWith('x-gateway-token', 'gateway-secret')
  })

  it('sets no gateway token when none is configured', () => {
    const req = makeReq()
    applyProxyIdentity(req, { action: 'set', value: 'alice@example.com' })
    expect(req.setHeader).toHaveBeenCalledTimes(1)
    expect(req.setHeader).toHaveBeenCalledWith('x-external-user-id', 'alice@example.com')
  })

  it('also removes authorization when asked to drop it (an ID token of the OIDC issuer)', () => {
    const req = makeReq()
    applyProxyIdentity(req, { action: 'set', value: 'alice@example.com' }, 'gateway-secret', true)
    expect(req.removeHeader).toHaveBeenCalledWith('authorization')
    expect(req.setHeader).toHaveBeenCalledWith('x-external-user-id', 'alice@example.com')
  })

  it('removes authorization when dropping it even when nothing is set', () => {
    const req = makeReq()
    applyProxyIdentity(req, { action: 'remove' }, 'gateway-secret', true)
    expect(req.removeHeader).toHaveBeenCalledWith('authorization')
    expect(req.setHeader).not.toHaveBeenCalled()
  })

  it('leaves authorization alone otherwise, a Factory bearer must reach Factory', () => {
    const withDefault = makeReq()
    applyProxyIdentity(withDefault, { action: 'set', value: 'alice@example.com' }, 'gateway-secret')
    expect(withDefault.removeHeader).not.toHaveBeenCalledWith('authorization')
    const explicit = makeReq()
    applyProxyIdentity(explicit, { action: 'set', value: 'alice@example.com' }, 'gateway-secret', false)
    expect(explicit.removeHeader).not.toHaveBeenCalledWith('authorization')
  })

  it('removes every client identity header and sets nothing, not even the gateway token', () => {
    const req = makeReq()
    applyProxyIdentity(req, { action: 'remove' }, 'gateway-secret')
    for (const header of clientHeaders) expect(req.removeHeader).toHaveBeenCalledWith(header)
    expect(req.setHeader).not.toHaveBeenCalled()
  })
})
