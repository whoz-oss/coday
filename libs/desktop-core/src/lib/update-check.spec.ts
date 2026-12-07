import * as fs from 'fs'
import * as os from 'os'
import * as path from 'path'
import {
  checkForUpdate,
  downloadInstaller,
  GitHubRelease,
  installerAssetName,
  parseUpdateChannel,
  selectLatestUpdate,
} from './update-check'

jest.mock('./logger', () => ({ log: jest.fn() }))

function release(tag: string, assetNames: string[], draft = false): GitHubRelease {
  return {
    tag_name: tag,
    draft,
    assets: assetNames.map((name) => ({ name, browser_download_url: `https://example.test/${tag}/${name}`, size: 42 })),
  }
}

const pkg = (v: string) => `Coday-${v}.pkg`
const exe = (v: string) => `Coday-Setup-${v}.exe`
const ws = (n: number, slug = 'forge') => `0.0.0-workstream-${slug}.${n}`

describe('parseUpdateChannel', () => {
  it('parses a workstream version', () => {
    expect(parseUpdateChannel('0.0.0-workstream-forge.421')).toEqual({ kind: 'workstream', slug: 'forge', build: 421 })
  })

  it('keeps a slug with dashes', () => {
    expect(parseUpdateChannel('0.0.0-workstream-talent-portal.3')).toEqual({
      kind: 'workstream',
      slug: 'talent-portal',
      build: 3,
    })
  })

  it('parses stable versions', () => {
    expect(parseUpdateChannel('3.40.1')).toEqual({ kind: 'stable', parts: [3, 40, 1] })
    expect(parseUpdateChannel('38.3.0')).toEqual({ kind: 'stable', parts: [38, 3, 0] })
  })

  it('returns null for unknown formats', () => {
    expect(parseUpdateChannel('1.2.3-beta.1')).toBeNull()
    expect(parseUpdateChannel('')).toBeNull()
  })
})

describe('installerAssetName', () => {
  it('names the installer of each platform', () => {
    expect(installerAssetName('darwin', '0.0.0-workstream-forge.421')).toBe('Coday-0.0.0-workstream-forge.421.pkg')
    expect(installerAssetName('win32', '0.0.0-workstream-forge.421')).toBe('Coday-Setup-0.0.0-workstream-forge.421.exe')
  })

  it('has no installer on linux', () => {
    expect(installerAssetName('linux', '3.40.1')).toBeNull()
  })
})

describe('selectLatestUpdate', () => {
  const releases: GitHubRelease[] = [
    release('workstream-forge-425', [pkg(ws(425)), exe(ws(425))]),
    release('workstream-other-999', [pkg(ws(999, 'other')), exe(ws(999, 'other'))]),
    release('workstream-forge-421', [pkg(ws(421)), exe(ws(421))]),
    release('workstream-forge-500', [pkg(ws(500)), exe(ws(500))], true),
    release('release/3.41.0', [pkg('3.41.0')]),
    release('workstream-forge-430', [pkg(ws(430)), exe(ws(430))]),
    release('workstream-forge-431', [exe(ws(431))]),
    release('workstream-forge-432', [pkg(ws(432))]),
  ]

  it('picks the newest newer release of the same workstream with the macOS installer', () => {
    const update = selectLatestUpdate(releases, ws(421), 'darwin')
    expect(update).toEqual({
      version: ws(432),
      tag: 'workstream-forge-432',
      assetName: pkg(ws(432)),
      downloadUrl: `https://example.test/workstream-forge-432/${pkg(ws(432))}`,
      size: 42,
    })
  })

  it('ignores other workstreams, drafts and releases without the installer', () => {
    const subset = releases.filter((r) => r.tag_name !== 'workstream-forge-432')
    expect(selectLatestUpdate(subset, ws(421), 'darwin')?.version).toBe(ws(430))
  })

  it('returns null when already on the newest build', () => {
    expect(selectLatestUpdate(releases, ws(432), 'darwin')).toBeNull()
  })

  it('only considers releases carrying the Windows installer on win32', () => {
    const update = selectLatestUpdate(releases, ws(421), 'win32')
    expect(update?.version).toBe(ws(431))
    expect(update?.assetName).toBe(exe(ws(431)))
  })

  it('proposes a stable release only to a stable app, when it has the installer', () => {
    expect(selectLatestUpdate(releases, '3.40.1', 'darwin')?.tag).toBe('release/3.41.0')
    expect(selectLatestUpdate(releases, '3.40.1', 'win32')).toBeNull()
  })

  it('compares stable versions numerically', () => {
    const list = [release('release/3.40.9', [pkg('3.40.9')]), release('release/3.40.10', [pkg('3.40.10')])]
    expect(selectLatestUpdate(list, '3.40.9', 'darwin')?.version).toBe('3.40.10')
    expect(selectLatestUpdate(list, '3.40.10', 'darwin')).toBeNull()
  })

  it('returns null for an unknown version or platform', () => {
    expect(selectLatestUpdate(releases, '1.2.3-beta.1', 'darwin')).toBeNull()
    expect(selectLatestUpdate(releases, ws(421), 'linux')).toBeNull()
  })
})

describe('checkForUpdate', () => {
  const okResponse = (body: unknown) => ({ ok: true, status: 200, json: async () => body }) as unknown as Response

  it('queries GitHub with the expected headers and returns the update', async () => {
    const fetchFn = jest.fn().mockResolvedValue(okResponse([release('workstream-forge-430', [pkg(ws(430))])]))
    const update = await checkForUpdate({
      currentVersion: ws(421),
      platform: 'darwin',
      fetchFn: fetchFn as unknown as typeof fetch,
      url: 'https://example.test/releases',
    })
    expect(update?.version).toBe(ws(430))
    expect(fetchFn).toHaveBeenCalledWith('https://example.test/releases', {
      headers: { Accept: 'application/vnd.github+json', 'User-Agent': 'Coday-Desktop' },
    })
  })

  it('rejects with the status when GitHub answers an error', async () => {
    const fetchFn = jest.fn().mockResolvedValue({ ok: false, status: 403 })
    await expect(
      checkForUpdate({ currentVersion: ws(421), platform: 'darwin', fetchFn: fetchFn as unknown as typeof fetch })
    ).rejects.toThrow('GitHub releases request failed: 403')
  })

  it('rejects when the response is not a list', async () => {
    const fetchFn = jest.fn().mockResolvedValue(okResponse({ message: 'nope' }))
    await expect(
      checkForUpdate({ currentVersion: ws(421), platform: 'darwin', fetchFn: fetchFn as unknown as typeof fetch })
    ).rejects.toThrow()
  })

  it('does not call the network for an unparsable version or an unsupported platform', async () => {
    const fetchFn = jest.fn()
    const typedFetch = fetchFn as unknown as typeof fetch
    await expect(
      checkForUpdate({ currentVersion: '1.2.3-beta.1', platform: 'darwin', fetchFn: typedFetch })
    ).resolves.toBeNull()
    await expect(
      checkForUpdate({ currentVersion: ws(421), platform: 'linux', fetchFn: typedFetch })
    ).resolves.toBeNull()
    expect(fetchFn).not.toHaveBeenCalled()
  })
})

describe('downloadInstaller', () => {
  let dir: string

  beforeEach(() => {
    dir = fs.mkdtempSync(path.join(os.tmpdir(), 'coday-update-'))
  })

  afterEach(() => {
    fs.rmSync(dir, { recursive: true, force: true })
  })

  it('writes the installer and leaves no temporary file', async () => {
    const destPath = path.join(dir, 'Coday.pkg')
    const fetchFn = jest.fn().mockResolvedValue(new Response('abc'))
    const result = await downloadInstaller({
      url: 'https://example.test/Coday.pkg',
      destPath,
      fetchFn: fetchFn as unknown as typeof fetch,
    })
    expect(result).toBe(destPath)
    expect(fs.readFileSync(destPath, 'utf8')).toBe('abc')
    expect(fs.readdirSync(dir)).toEqual(['Coday.pkg'])
  })

  it('overwrites an existing file', async () => {
    const destPath = path.join(dir, 'Coday.pkg')
    fs.writeFileSync(destPath, 'old')
    const fetchFn = jest.fn().mockResolvedValue(new Response('new'))
    await downloadInstaller({ url: 'https://example.test/x', destPath, fetchFn: fetchFn as unknown as typeof fetch })
    expect(fs.readFileSync(destPath, 'utf8')).toBe('new')
  })

  it('rejects and leaves no file when the server answers an error', async () => {
    const destPath = path.join(dir, 'Coday.pkg')
    const fetchFn = jest.fn().mockResolvedValue(new Response('nope', { status: 404 }))
    await expect(
      downloadInstaller({ url: 'https://example.test/x', destPath, fetchFn: fetchFn as unknown as typeof fetch })
    ).rejects.toThrow('404')
    expect(fs.readdirSync(dir)).toEqual([])
  })
})
