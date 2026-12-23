import { generateKeyPairSync, sign, type JsonWebKey, type KeyObject } from 'node:crypto'
import {
  createIdentityTokenVerifier,
  extractToken,
  isIssuedBy,
  parseCfAccessConfig,
  parseOidcConfig,
  type IdentityTokenConfig,
  type KeyFetcher,
} from './identity-token'

const ISSUER = 'https://myteam.cloudflareaccess.com'
const AUD = 'app-audience-tag'
const NOW_MS = 1_800_000_000_000
const NOW_S = NOW_MS / 1000

const config: IdentityTokenConfig = {
  label: 'Cloudflare Access',
  issuers: [ISSUER],
  audiences: [AUD],
  jwksUrl: `${ISSUER}/cdn-cgi/access/certs`,
  source: 'cf-access-jwt-assertion',
  requireVerifiedEmail: false,
}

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

describe('createIdentityTokenVerifier (Cloudflare Access)', () => {
  const k1 = keyPair('k1')
  let fetchKeys: jest.Mock<ReturnType<KeyFetcher>, Parameters<KeyFetcher>>
  let now: number

  const verifier = () => createIdentityTokenVerifier(config, { fetchKeys, now: () => now })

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

  it('does not require email_verified, which Cloudflare Access does not send', async () => {
    await expect(verifier().verify(signedJwt(validClaims({ email_verified: false }), k1.privateKey))).resolves.toBe(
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

  it('keeps the good keys when a refresh returns an empty or unusable key set', async () => {
    const v = verifier()
    await expect(v.verify(signedJwt(validClaims(), k1.privateKey))).resolves.toBe('alice@example.com')

    fetchKeys.mockResolvedValue([])
    now += 3_700_000 // past the cache TTL: a refresh is due
    const token = signedJwt(validClaims({ exp: now / 1000 + 300, nbf: now / 1000 - 10 }), k1.privateKey)
    await expect(v.verify(token)).resolves.toBe('alice@example.com')
    expect(fetchKeys).toHaveBeenCalledTimes(2)

    fetchKeys.mockResolvedValue([{ kid: 'broken', kty: 'RSA' }])
    now += 3_700_000
    const later = signedJwt(validClaims({ exp: now / 1000 + 300, nbf: now / 1000 - 10 }), k1.privateKey)
    await expect(v.verify(later)).resolves.toBe('alice@example.com')
    expect(fetchKeys).toHaveBeenCalledTimes(3)
  })
})

describe('createIdentityTokenVerifier (OIDC, Google)', () => {
  const CLIENT_ID = '1234567890-abc.apps.googleusercontent.com'
  const k1 = keyPair('k1')
  let fetchKeys: jest.Mock<ReturnType<KeyFetcher>, Parameters<KeyFetcher>>
  let now: number

  const oidcConfig = (): IdentityTokenConfig =>
    parseOidcConfig({
      CODAY_OIDC_ISSUER: 'https://accounts.google.com',
      CODAY_OIDC_AUDIENCE: CLIENT_ID,
    }) as IdentityTokenConfig
  const verifier = () => createIdentityTokenVerifier(oidcConfig(), { fetchKeys, now: () => now })
  const claims = (overrides: object = {}) =>
    validClaims({ iss: 'https://accounts.google.com', aud: CLIENT_ID, email_verified: true, ...overrides })

  beforeEach(() => {
    now = NOW_MS
    fetchKeys = jest.fn<ReturnType<KeyFetcher>, Parameters<KeyFetcher>>(async () => [k1.jwk])
  })

  it('accepts a valid Google ID token and downloads the keys from the Google JWKS URL', async () => {
    await expect(verifier().verify(signedJwt(claims(), k1.privateKey))).resolves.toBe('alice@example.com')
    expect(fetchKeys).toHaveBeenCalledWith('https://www.googleapis.com/oauth2/v3/certs')
  })

  it('accepts both forms of the Google issuer', async () => {
    const v = verifier()
    await expect(v.verify(signedJwt(claims({ iss: 'https://accounts.google.com' }), k1.privateKey))).resolves.toBe(
      'alice@example.com'
    )
    await expect(v.verify(signedJwt(claims({ iss: 'accounts.google.com' }), k1.privateKey))).resolves.toBe(
      'alice@example.com'
    )
  })

  it('rejects another audience, or none', async () => {
    const v = verifier()
    await expect(v.verify(signedJwt(claims({ aud: 'another-client' }), k1.privateKey))).resolves.toBeNull()
    await expect(v.verify(signedJwt(claims({ aud: undefined }), k1.privateKey))).resolves.toBeNull()
  })

  it('rejects another issuer', async () => {
    await expect(
      verifier().verify(signedJwt(claims({ iss: 'https://accounts.evil.com' }), k1.privateKey))
    ).resolves.toBeNull()
  })

  it('rejects an email_verified that is false, missing, or the string "true"', async () => {
    const v = verifier()
    await expect(v.verify(signedJwt(claims({ email_verified: false }), k1.privateKey))).resolves.toBeNull()
    await expect(v.verify(signedJwt(claims({ email_verified: undefined }), k1.privateKey))).resolves.toBeNull()
    await expect(v.verify(signedJwt(claims({ email_verified: 'true' }), k1.privateKey))).resolves.toBeNull()
  })

  it('rejects an expired token', async () => {
    await expect(verifier().verify(signedJwt(claims({ exp: NOW_S - 120 }), k1.privateKey))).resolves.toBeNull()
  })

  it('rejects alg none, HS256 and a forged signature', async () => {
    const v = verifier()
    const unsigned = `${b64({ alg: 'none', typ: 'JWT' })}.${b64(claims({ email: 'admin@example.com' }))}.anything`
    await expect(v.verify(unsigned)).resolves.toBeNull()
    await expect(v.verify(signedJwt(claims(), k1.privateKey, { alg: 'HS256', kid: 'k1' }))).resolves.toBeNull()
    await expect(v.verify(signedJwt(claims(), keyPair('k1').privateKey))).resolves.toBeNull()
  })

  it('rejects an unknown kid', async () => {
    const token = signedJwt(claims(), k1.privateKey, { alg: 'RS256', kid: 'unknown' })
    await expect(verifier().verify(token)).resolves.toBeNull()
  })
})

describe('isIssuedBy', () => {
  const google = { issuers: ['https://accounts.google.com', 'accounts.google.com'] }
  const unsigned = (claims: object) => `${b64({ alg: 'RS256', kid: 'k1' })}.${b64(claims)}.sig`

  it('is true when the unverified iss is one of the issuers, signature or not', () => {
    expect(isIssuedBy(google, unsigned({ iss: 'https://accounts.google.com' }))).toBe(true)
    expect(isIssuedBy(google, unsigned({ iss: 'accounts.google.com' }))).toBe(true)
    expect(isIssuedBy(google, ` ${unsigned({ iss: 'accounts.google.com' })} `)).toBe(true)
  })

  it('is false for another issuer, such as a Factory bearer', () => {
    expect(isIssuedBy(google, unsigned({ iss: 'factory' }))).toBe(false)
    expect(isIssuedBy(google, unsigned({ iss: ['https://accounts.google.com'] }))).toBe(false)
  })

  it('is false without an iss', () => {
    expect(isIssuedBy(google, unsigned({ sub: 'factory' }))).toBe(false)
  })

  it('is false on garbage, without throwing', () => {
    for (const token of ['', 'abc', 'abc.def.ghi', 'a.%%%.c', 'a.b', 'a.b.c.d', `a.${b64([1])}.c`]) {
      expect(isIssuedBy(google, token)).toBe(false)
    }
  })

  it('is false for a value that is not a Bearer token at all', () => {
    expect(isIssuedBy(google, 'Basic dXNlcjpwYXNz')).toBe(false)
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
    ).toEqual({ ...config, audiences: ['a', 'b'] })
    expect(
      parseCfAccessConfig({
        CODAY_CF_ACCESS_TEAM_DOMAIN: 'https://myteam.cloudflareaccess.com/',
        CODAY_CF_ACCESS_AUD: 'a',
      })
    ).toEqual({ ...config, audiences: ['a'] })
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

describe('parseOidcConfig', () => {
  it('is undefined when nothing is configured', () => {
    expect(parseOidcConfig({})).toBeUndefined()
    expect(parseOidcConfig({ CODAY_OIDC_ISSUER: ' ', CODAY_OIDC_AUDIENCE: ' , ' })).toBeUndefined()
  })

  it('defaults the Google issuers and key set, and requires a verified email read from the Bearer', () => {
    expect(parseOidcConfig({ CODAY_OIDC_ISSUER: 'https://accounts.google.com/', CODAY_OIDC_AUDIENCE: 'a, b' })).toEqual(
      {
        label: 'OIDC',
        issuers: ['https://accounts.google.com', 'accounts.google.com'],
        audiences: ['a', 'b'],
        jwksUrl: 'https://www.googleapis.com/oauth2/v3/certs',
        source: 'authorization-bearer',
        requireVerifiedEmail: true,
      }
    )
  })

  it('takes the JWKS URL of a non-Google issuer, normalising the issuer', () => {
    expect(
      parseOidcConfig({
        CODAY_OIDC_ISSUER: 'https://login.example.com/realms/main/',
        CODAY_OIDC_AUDIENCE: 'a',
        CODAY_OIDC_JWKS_URL: 'https://login.example.com/realms/main/certs',
      })
    ).toMatchObject({
      issuers: ['https://login.example.com/realms/main'],
      jwksUrl: 'https://login.example.com/realms/main/certs',
    })
  })

  it('lets CODAY_OIDC_JWKS_URL override the Google default', () => {
    expect(
      parseOidcConfig({
        CODAY_OIDC_ISSUER: 'https://accounts.google.com',
        CODAY_OIDC_AUDIENCE: 'a',
        CODAY_OIDC_JWKS_URL: 'https://keys.example.com/jwks',
      })?.jwksUrl
    ).toBe('https://keys.example.com/jwks')
  })

  it('refuses a half configuration, naming the missing variable', () => {
    expect(() => parseOidcConfig({ CODAY_OIDC_ISSUER: 'https://accounts.google.com' })).toThrow('CODAY_OIDC_AUDIENCE')
    expect(() => parseOidcConfig({ CODAY_OIDC_AUDIENCE: 'a' })).toThrow('CODAY_OIDC_ISSUER is missing')
    expect(() => parseOidcConfig({ CODAY_OIDC_JWKS_URL: 'https://keys.example.com/jwks' })).toThrow(
      'CODAY_OIDC_ISSUER is missing'
    )
  })

  it('requires CODAY_OIDC_JWKS_URL for an issuer other than Google', () => {
    expect(() => parseOidcConfig({ CODAY_OIDC_ISSUER: 'https://login.example.com', CODAY_OIDC_AUDIENCE: 'a' })).toThrow(
      'CODAY_OIDC_JWKS_URL is required'
    )
  })

  it('refuses an issuer or a JWKS URL that is not https', () => {
    expect(() =>
      parseOidcConfig({ CODAY_OIDC_ISSUER: 'http://accounts.google.com', CODAY_OIDC_AUDIENCE: 'a' })
    ).toThrow('Invalid CODAY_OIDC_ISSUER')
    expect(() =>
      parseOidcConfig({
        CODAY_OIDC_ISSUER: 'https://accounts.google.com',
        CODAY_OIDC_AUDIENCE: 'a',
        CODAY_OIDC_JWKS_URL: 'http://keys.example.com/jwks',
      })
    ).toThrow('Invalid CODAY_OIDC_JWKS_URL')
  })
})

describe('extractToken', () => {
  const oidc = { source: 'authorization-bearer' } as const
  const cf = { source: 'cf-access-jwt-assertion' } as const

  it('reads the Bearer of Authorization, whatever the case of the scheme', () => {
    expect(extractToken(oidc, { authorization: 'Bearer abc.def.ghi' })).toBe('abc.def.ghi')
    expect(extractToken(oidc, { authorization: 'bearer abc.def.ghi' })).toBe('abc.def.ghi')
    expect(extractToken(oidc, { authorization: 'BEARER   abc.def.ghi ' })).toBe('abc.def.ghi')
  })

  it('returns undefined without a usable Bearer', () => {
    expect(extractToken(oidc, {})).toBeUndefined()
    expect(extractToken(oidc, { authorization: '' })).toBeUndefined()
    expect(extractToken(oidc, { authorization: 'Bearer ' })).toBeUndefined()
    expect(extractToken(oidc, { authorization: 'Basic dXNlcjpwYXNz' })).toBeUndefined()
    expect(extractToken(oidc, { authorization: 'abc.def.ghi' })).toBeUndefined()
    expect(extractToken(oidc, { authorization: ['Bearer a.b.c', 'Bearer d.e.f'] })).toBeUndefined()
  })

  it('reads the raw value of the Cloudflare Access header, and not Authorization', () => {
    expect(extractToken(cf, { 'cf-access-jwt-assertion': 'abc.def.ghi' })).toBe('abc.def.ghi')
    expect(extractToken(cf, { authorization: 'Bearer abc.def.ghi' })).toBeUndefined()
    expect(extractToken(cf, { 'cf-access-jwt-assertion': ['a', 'b'] })).toBeUndefined()
    expect(extractToken(cf, { 'cf-access-jwt-assertion': '' })).toBeUndefined()
  })

  it('does not read the Cloudflare Access header for an OIDC source', () => {
    expect(extractToken(oidc, { 'cf-access-jwt-assertion': 'abc.def.ghi' })).toBeUndefined()
  })
})
