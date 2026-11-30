import { resolveCodayWebSpec } from './coday-web-spec'

jest.mock('./logger', () => ({ log: jest.fn() }))

describe('resolveCodayWebSpec', () => {
  const originalEnv = process.env

  beforeEach(() => {
    process.env = { ...originalEnv }
    delete process.env['CODAY_WEB_VERSION']
  })

  afterEach(() => {
    process.env = originalEnv
  })

  it('pins a packaged app to its own version', () => {
    const app = { isPackaged: true, getVersion: () => '0.0.0-workstream-forge.12' }
    expect(resolveCodayWebSpec(app)).toBe('@whoz-oss/coday-web@0.0.0-workstream-forge.12')
  })

  it('lets CODAY_WEB_VERSION win over the app version', () => {
    process.env['CODAY_WEB_VERSION'] = 'workstream-forge'
    const app = { isPackaged: true, getVersion: () => '0.0.0-workstream-forge.12' }
    expect(resolveCodayWebSpec(app)).toBe('@whoz-oss/coday-web@workstream-forge')
  })

  it('returns the bare package name for an unpackaged app', () => {
    const app = { isPackaged: false, getVersion: () => '38.3.0' }
    expect(resolveCodayWebSpec(app)).toBe('@whoz-oss/coday-web')
  })
})
