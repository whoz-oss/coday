import { generateKeyPairSync, sign, type JsonWebKey, type KeyObject } from 'node:crypto'
import * as fs from 'fs'
import http from 'node:http'
import type { AddressInfo } from 'node:net'
import * as os from 'os'
import * as path from 'path'
import { CodayOptions } from './coday-options-utils'
import { createWebApp } from './web-server'

/**
 * The `--auth` wiring end to end: Express with an OIDC verifier configured (Google), in front of a fake AgentOS /
 * Factory that records the headers it receives. The Google key set is injected, nothing leaves the machine.
 */
describe('createWebApp with --auth and an OIDC verifier', () => {
  const CLIENT_ID = '1234567890-abc.apps.googleusercontent.com'
  const GATEWAY_TOKEN = 'gateway-secret-of-at-least-32-characters'
  const NOW_MS = Date.now()
  const NOW_S = NOW_MS / 1000
  const ENV_KEYS = [
    'CODAY_CLIENT_PATH',
    'CODAY_FACTORY_COCKPIT_PATH',
    'AGENTOS_URL',
    'FACTORY_URL',
    'CODAY_NO_FACTORY',
    'CODAY_GATEWAY_TOKEN',
    'AGENTOS_SECURITY_GATEWAY_TOKEN',
    'CODAY_OIDC_ISSUER',
    'CODAY_OIDC_AUDIENCE',
    'CODAY_OIDC_JWKS_URL',
    'CODAY_CF_ACCESS_TEAM_DOMAIN',
    'CODAY_CF_ACCESS_AUD',
    'BUILD_ENV',
  ] as const
  const savedEnv = Object.fromEntries(ENV_KEYS.map((key) => [key, process.env[key]]))

  const google = generateKeyPairSync('rsa', { modulusLength: 2048 })
  const googleJwk: JsonWebKey = { ...google.publicKey.export({ format: 'jwk' }), kid: 'g1', alg: 'RS256', use: 'sig' }

  const b64 = (value: object): string => Buffer.from(JSON.stringify(value)).toString('base64url')
  const rs256 = (claims: object, privateKey: KeyObject = google.privateKey): string => {
    const input = `${b64({ alg: 'RS256', kid: 'g1' })}.${b64(claims)}`
    return `${input}.${sign('sha256', Buffer.from(input), privateKey).toString('base64url')}`
  }
  const googleClaims = (overrides: object = {}) => ({
    iss: 'https://accounts.google.com',
    aud: CLIENT_ID,
    email: 'alice@example.com',
    email_verified: true,
    exp: NOW_S + 300,
    ...overrides,
  })

  let dir: string
  let upstream: http.Server
  let received: http.IncomingHttpHeaders | undefined
  let server: http.Server
  let port: number

  beforeEach(async () => {
    dir = fs.mkdtempSync(path.join(os.tmpdir(), 'web-app-auth-'))
    const client = path.join(dir, 'client')
    const cockpit = path.join(dir, 'cockpit')
    for (const d of [client, cockpit]) {
      fs.mkdirSync(d)
      fs.writeFileSync(path.join(d, 'index.html'), '<!doctype html>')
    }
    received = undefined
    upstream = http.createServer((req, res) => {
      received = req.headers
      res.end('ok')
    })
    const upstreamPort = await new Promise<number>((resolve) =>
      upstream.listen(0, '127.0.0.1', () => resolve((upstream.address() as AddressInfo).port))
    )

    for (const key of ENV_KEYS) delete process.env[key]
    process.env['CODAY_CLIENT_PATH'] = client
    process.env['CODAY_FACTORY_COCKPIT_PATH'] = cockpit
    process.env['AGENTOS_URL'] = `http://127.0.0.1:${upstreamPort}`
    process.env['FACTORY_URL'] = `http://127.0.0.1:${upstreamPort}`
    process.env['CODAY_GATEWAY_TOKEN'] = GATEWAY_TOKEN
    process.env['CODAY_OIDC_ISSUER'] = 'https://accounts.google.com'
    process.env['CODAY_OIDC_AUDIENCE'] = CLIENT_ID

    const options: CodayOptions = { configDir: dir, auth: true, host: '127.0.0.1', noOpen: true }
    server = http.createServer(
      createWebApp({
        codayOptions: options,
        setupEnabled: false,
        identityTokenVerifierOptions: { fetchKeys: async () => [googleJwk], now: () => NOW_MS },
      })
    )
    port = await new Promise<number>((resolve) =>
      server.listen(0, '127.0.0.1', () => resolve((server.address() as AddressInfo).port))
    )
  })

  afterEach(async () => {
    for (const key of ENV_KEYS) {
      const value = savedEnv[key]
      if (value === undefined) delete process.env[key]
      else process.env[key] = value
    }
    await new Promise<void>((resolve) => server.close(() => resolve()))
    await new Promise<void>((resolve) => upstream.close(() => resolve()))
    fs.rmSync(dir, { recursive: true, force: true })
  })

  /** Calls Express and returns the headers the upstream received, or undefined if it was never reached. */
  const callUpstream = (
    urlPath: string,
    headers: Record<string, string>
  ): Promise<{ status: number; upstreamHeaders: http.IncomingHttpHeaders | undefined }> =>
    new Promise((resolve, reject) => {
      http
        .get({ host: '127.0.0.1', port, path: urlPath, headers }, (res) => {
          res.resume()
          res.on('end', () => resolve({ status: res.statusCode ?? 0, upstreamHeaders: received }))
        })
        .on('error', reject)
    })

  it('turns a valid Google ID token into the identity, and does not forward the token', async () => {
    const { status, upstreamHeaders } = await callUpstream('/api/agentos/api/namespaces', {
      Authorization: `Bearer ${rs256(googleClaims())}`,
      'X-Forwarded-Email': 'victim@example.com',
    })
    expect(status).toBe(200)
    expect(upstreamHeaders?.['x-external-user-id']).toBe('alice@example.com')
    expect(upstreamHeaders?.['x-gateway-token']).toBe(GATEWAY_TOKEN)
    expect(upstreamHeaders?.['authorization']).toBeUndefined()
    expect(upstreamHeaders?.['x-forwarded-email']).toBeUndefined()
  })

  it('does the same on the Factory API', async () => {
    const { upstreamHeaders } = await callUpstream('/api/factory/workflows', {
      Authorization: `Bearer ${rs256(googleClaims())}`,
    })
    expect(upstreamHeaders?.['x-external-user-id']).toBe('alice@example.com')
    expect(upstreamHeaders?.['authorization']).toBeUndefined()
  })

  it('ignores a spoofed x-forwarded-email when there is no token', async () => {
    const { status, upstreamHeaders } = await callUpstream('/api/agentos/api/namespaces', {
      'X-Forwarded-Email': 'victim@example.com',
    })
    expect(status).toBe(200)
    expect(upstreamHeaders?.['x-external-user-id']).toBeUndefined()
    expect(upstreamHeaders?.['x-gateway-token']).toBeUndefined()
    expect(upstreamHeaders?.['x-forwarded-email']).toBeUndefined()
  })

  it.each([
    [
      'forged (another key)',
      () =>
        rs256(
          googleClaims({ email: 'admin@example.com' }),
          generateKeyPairSync('rsa', { modulusLength: 2048 }).privateKey
        ),
    ],
    ['expired', () => rs256(googleClaims({ exp: NOW_S - 3600 }))],
    ['of another audience', () => rs256(googleClaims({ aud: 'another-client' }))],
    ['with an unverified email', () => rs256(googleClaims({ email_verified: false }))],
  ])('gives no identity to a Google token that is %s, and still does not forward it', async (_name, token) => {
    const { upstreamHeaders } = await callUpstream('/api/agentos/api/namespaces', {
      Authorization: `Bearer ${token()}`,
      'X-Forwarded-Email': 'victim@example.com',
    })
    expect(upstreamHeaders?.['x-external-user-id']).toBeUndefined()
    expect(upstreamHeaders?.['x-gateway-token']).toBeUndefined()
    expect(upstreamHeaders?.['authorization']).toBeUndefined()
  })

  it('forwards a bearer that is not from the OIDC issuer unchanged (a Factory bearer), with no identity', async () => {
    const hs256 = `${b64({ alg: 'HS256', typ: 'JWT' })}.${b64({ iss: 'factory', sub: 'worker' })}.signature`
    for (const bearer of ['Bearer abc.def.ghi', `Bearer ${hs256}`]) {
      const { upstreamHeaders } = await callUpstream('/api/factory/workflows', { Authorization: bearer })
      expect(upstreamHeaders?.['authorization']).toBe(bearer)
      expect(upstreamHeaders?.['x-external-user-id']).toBeUndefined()
      expect(upstreamHeaders?.['x-gateway-token']).toBeUndefined()
    }
  })

  it('never forwards a client-sent identity or gateway token when there is no identity', async () => {
    const { upstreamHeaders } = await callUpstream('/api/agentos/api/namespaces', {
      'X-Gateway-Token': GATEWAY_TOKEN,
      'X-External-User-Id': 'victim@example.com',
    })
    expect(upstreamHeaders?.['x-gateway-token']).toBeUndefined()
    expect(upstreamHeaders?.['x-external-user-id']).toBeUndefined()
  })
})
