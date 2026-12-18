import { generateKeyPairSync, sign, type JsonWebKey, type KeyObject } from 'node:crypto'
import { createCfAccessVerifier, parseCfAccessConfig, type CfAccessConfig, type KeyFetcher } from './cloudflare-access'

const ISSUER = 'https://myteam.cloudflareaccess.com'
const AUD = 'app-audience-tag'
const NOW_MS = 1_800_000_000_000
const NOW_S = NOW_MS / 1000

const config: CfAccessConfig = { issuer: ISSUER, audiences: [AUD] }

function keyPair(kid: string): { privateKey: KeyObject; jwk: JsonWebKey } {
  const { privateKey, publicKey } = generateKeyPairSync('rsa', { modulusLength: 2048 })
  return { privateKey, jwk: { ...publicKey.export({ format: 'jwk' }), kid, alg: 'RS256', use: 'sig' } }
}

const b64 = (value: object): string => Buffer.from(JSON.stringify(value)).toString('base64url')

function signedJwt(claims: object, privateKey: KeyObject, header: object = { alg: 'RS256', kid: 'k1' }): string {
  const signingInput = `${b64(header)}.${b64(claims)}`
  const signature = sign('sha256', Buffer.from(signingInput), privateKey).toString('base64url')
  return `${signingInput}.${signature}`
}

const validClaims = (overrides: object = {}) => ({
  email: 'alice@example.com',
  iss: ISSUER,
  aud: [AUD],
  exp: NOW_S + 300,
  nbf: NOW_S - 10,
  ...overrides,
})

describe('createCfAccessVerifier', () => {
  const k1 = keyPair('k1')
  let fetchKeys: jest.Mock<ReturnType<KeyFetcher>, Parameters<KeyFetcher>>
  let now: number

  const verifier = () => createCfAccessVerifier(config, { fetchKeys, now: () => now })

  beforeEach(() => {
    now = NOW_MS
    fetchKeys = jest.fn<ReturnType<KeyFetcher>, Parameters<KeyFetcher>>(async () => [k1.jwk])
  })

  it('returns the email of a token signed by the team, for the application, unexpired', async () => {
    await expect(verifier().verify(signedJwt(validClaims(), k1.privateKey))).resolves.toBe('alice@example.com')
    expect(fetchKeys).toHaveBeenCalledWith(`${ISSUER}/cdn-cgi/access/certs`)
  })

  it('accepts an aud given as a single string', async () => {
    await expect(verifier().verify(signedJwt(validClaims({ aud: AUD }), k1.privateKey))).resolves.toBe(
      'alice@example.com'
    )
  })

  it('rejects an unsigned token (alg none), the forgery any client can write', async () => {
    const forged = `${b64({ alg: 'none', typ: 'JWT' })}.${b64(validClaims({ email: 'admin@example.com' }))}.anything-here`
    await expect(verifier().verify(forged)).resolves.toBeNull()
  })

  it('rejects a token signed by another key under a known kid', async () => {
    const other = keyPair('k1')
    await expect(verifier().verify(signedJwt(validClaims(), other.privateKey))).resolves.toBeNull()
  })

  it('rejects a token whose payload was changed after signing', async () => {
    const [header, , signature] = signedJwt(validClaims(), k1.privateKey).split('.')
    const tampered = `${header}.${b64(validClaims({ email: 'admin@example.com' }))}.${signature}`
    await expect(verifier().verify(tampered)).resolves.toBeNull()
  })

  it('rejects an algorithm other than RS256, even with a valid RSA signature', async () => {
    const token = signedJwt(validClaims(), k1.privateKey, { alg: 'HS256', kid: 'k1' })
    await expect(verifier().verify(token)).resolves.toBeNull()
  })

  it('rejects a token of another team or another application', async () => {
    const v = verifier()
    await expect(
      v.verify(signedJwt(validClaims({ iss: 'https://evil.cloudflareaccess.com' }), k1.privateKey))
    ).resolves.toBeNull()
    await expect(v.verify(signedJwt(validClaims({ aud: ['another-app'] }), k1.privateKey))).resolves.toBeNull()
    await expect(v.verify(signedJwt(validClaims({ aud: undefined }), k1.privateKey))).resolves.toBeNull()
  })

  it('rejects an expired token, a token without exp and a token not valid yet', async () => {
    const v = verifier()
    await expect(v.verify(signedJwt(validClaims({ exp: NOW_S - 120 }), k1.privateKey))).resolves.toBeNull()
    await expect(v.verify(signedJwt(validClaims({ exp: undefined }), k1.privateKey))).resolves.toBeNull()
    await expect(v.verify(signedJwt(validClaims({ nbf: NOW_S + 120 }), k1.privateKey))).resolves.toBeNull()
  })

  it('tolerates a small clock skew', async () => {
    await expect(verifier().verify(signedJwt(validClaims({ exp: NOW_S - 30 }), k1.privateKey))).resolves.toBe(
      'alice@example.com'
    )
  })

  it('rejects a valid token without an email', async () => {
    await expect(verifier().verify(signedJwt(validClaims({ email: '' }), k1.privateKey))).resolves.toBeNull()
  })

  it('rejects garbage without throwing', async () => {
    const v = verifier()
    for (const token of ['', 'onlyone', 'a.b', 'a.%%%.c', 'not.a.valid.jwt']) {
      await expect(v.verify(token)).resolves.toBeNull()
    }
  })

  it('caches the keys, and downloads them again for an unknown kid at most once per interval', async () => {
    const v = verifier()
    await v.verify(signedJwt(validClaims(), k1.privateKey))
    await v.verify(signedJwt(validClaims(), k1.privateKey))
    expect(fetchKeys).toHaveBeenCalledTimes(1)

    const unknown = signedJwt(validClaims(), k1.privateKey, { alg: 'RS256', kid: 'forged-kid' })
    now += 31_000
    await expect(v.verify(unknown)).resolves.toBeNull()
    await expect(v.verify(unknown)).resolves.toBeNull()
    expect(fetchKeys).toHaveBeenCalledTimes(2)
  })

  it('picks up a rotated key', async () => {
    const k2 = keyPair('k2')
    const v = verifier()
    await v.verify(signedJwt(validClaims(), k1.privateKey))
    fetchKeys.mockResolvedValue([k1.jwk, k2.jwk])
    now += 31_000

    const token = signedJwt(validClaims({ exp: now / 1000 + 300 }), k2.privateKey, { alg: 'RS256', kid: 'k2' })
    await expect(v.verify(token)).resolves.toBe('alice@example.com')
  })

  it('trusts nobody when the keys cannot be downloaded', async () => {
    fetchKeys.mockRejectedValue(new Error('network down'))
    await expect(verifier().verify(signedJwt(validClaims(), k1.privateKey))).resolves.toBeNull()
  })
})

describe('parseCfAccessConfig', () => {
  it('is undefined when nothing is configured', () => {
    expect(parseCfAccessConfig({})).toBeUndefined()
    expect(parseCfAccessConfig({ CODAY_CF_ACCESS_TEAM_DOMAIN: ' ', CODAY_CF_ACCESS_AUD: ' , ' })).toBeUndefined()
  })

  it('builds the issuer from a host or an https URL, and splits the audiences', () => {
    expect(
      parseCfAccessConfig({ CODAY_CF_ACCESS_TEAM_DOMAIN: 'myteam.cloudflareaccess.com', CODAY_CF_ACCESS_AUD: 'a, b' })
    ).toEqual({ issuer: ISSUER, audiences: ['a', 'b'] })
    expect(
      parseCfAccessConfig({
        CODAY_CF_ACCESS_TEAM_DOMAIN: 'https://myteam.cloudflareaccess.com/',
        CODAY_CF_ACCESS_AUD: 'a',
      })
    ).toEqual({ issuer: ISSUER, audiences: ['a'] })
  })

  it('refuses a half configuration', () => {
    expect(() => parseCfAccessConfig({ CODAY_CF_ACCESS_TEAM_DOMAIN: 'myteam.cloudflareaccess.com' })).toThrow(
      'CODAY_CF_ACCESS_AUD'
    )
    expect(() => parseCfAccessConfig({ CODAY_CF_ACCESS_AUD: 'a' })).toThrow('CODAY_CF_ACCESS_TEAM_DOMAIN')
  })

  it('refuses a team domain that is not a plain https host', () => {
    for (const team of ['http://myteam.cloudflareaccess.com', 'myteam.cloudflareaccess.com/path', 'https://u@host']) {
      expect(() => parseCfAccessConfig({ CODAY_CF_ACCESS_TEAM_DOMAIN: team, CODAY_CF_ACCESS_AUD: 'a' })).toThrow(
        'Invalid CODAY_CF_ACCESS_TEAM_DOMAIN'
      )
    }
  })
})
