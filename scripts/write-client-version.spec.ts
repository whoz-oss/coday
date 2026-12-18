import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { spawnSync } from 'node:child_process'

describe('write-client-version', () => {
  const script = resolve(__dirname, 'write-client-version.mjs')
  const repoRoot = resolve(__dirname, '..')
  let dir: string

  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), 'write-client-version-'))
  })

  afterEach(() => {
    rmSync(dir, { recursive: true, force: true })
  })

  function run(cwd: string, packageContent: string) {
    const packageFile = join(dir, 'package.json')
    const out = join(dir, 'out')
    writeFileSync(packageFile, packageContent)
    const result = spawnSync(process.execPath, [script, '--package', packageFile, '--out', out], {
      cwd,
      encoding: 'utf8',
    })
    return { result, versionFile: join(out, 'version.json') }
  }

  it('writes the version and a build suffixed by the short commit hash', () => {
    const { result, versionFile } = run(repoRoot, JSON.stringify({ version: '9.9.9' }))
    expect(result.status).toBe(0)
    const written = JSON.parse(readFileSync(versionFile, 'utf8'))
    expect(written.version).toBe('9.9.9')
    expect(written.build).toMatch(/^9\.9\.9\+[0-9a-f]{7,}$/)
  })

  it('falls back to a UTC timestamp outside a git repository', () => {
    const nonGitDir = mkdtempSync(join(tmpdir(), 'write-client-version-nogit-'))
    try {
      const { result, versionFile } = run(nonGitDir, JSON.stringify({ version: '9.9.9' }))
      expect(result.status).toBe(0)
      const written = JSON.parse(readFileSync(versionFile, 'utf8'))
      expect(written.build).toMatch(/^9\.9\.9\+\d{14}$/)
    } finally {
      rmSync(nonGitDir, { recursive: true, force: true })
    }
  })

  it('fails when the package has no version', () => {
    const { result } = run(repoRoot, JSON.stringify({ name: 'no-version' }))
    expect(result.status).toBe(1)
    expect(result.stderr).toContain('no version')
  })
})
