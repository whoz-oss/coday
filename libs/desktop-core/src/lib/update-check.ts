import * as fs from 'fs'
import { Readable } from 'stream'
import { pipeline } from 'stream/promises'
import { log } from './logger'

export const RELEASES_API_URL = 'https://api.github.com/repos/whoz-oss/coday/releases?per_page=100'

/**
 * Update channel of the running app, derived from its version:
 * - workstream build `0.0.0-workstream-<slug>.<n>` follows the releases of the same workstream
 * - stable build `X.Y.Z` follows the `release/X.Y.Z` releases
 */
export type UpdateChannel =
  | { kind: 'workstream'; slug: string; build: number }
  | { kind: 'stable'; parts: [number, number, number] }

export interface ReleaseAsset {
  name: string
  browser_download_url: string
  size?: number
}

export interface GitHubRelease {
  tag_name: string
  draft?: boolean
  assets: ReleaseAsset[]
}

export interface AvailableUpdate {
  /** e.g. 0.0.0-workstream-forge.430 */
  version: string
  /** e.g. workstream-forge-430 */
  tag: string
  /** e.g. Coday-0.0.0-workstream-forge.430.pkg */
  assetName: string
  downloadUrl: string
  size?: number
}

const WORKSTREAM_VERSION = /^0\.0\.0-workstream-([a-z0-9]+(?:-[a-z0-9]+)*)\.(\d+)$/
const STABLE_VERSION = /^(\d+)\.(\d+)\.(\d+)$/
const WORKSTREAM_TAG = /^workstream-([a-z0-9]+(?:-[a-z0-9]+)*)-(\d+)$/
const STABLE_TAG = /^release\/(\d+)\.(\d+)\.(\d+)$/

/**
 * Work out the update channel of a version, or null when the version follows no known channel.
 */
export function parseUpdateChannel(version: string): UpdateChannel | null {
  const workstream = WORKSTREAM_VERSION.exec(version)
  if (workstream) {
    return { kind: 'workstream', slug: workstream[1] as string, build: Number(workstream[2]) }
  }
  const stable = STABLE_VERSION.exec(version)
  if (stable) {
    return { kind: 'stable', parts: [Number(stable[1]), Number(stable[2]), Number(stable[3])] }
  }
  return null
}

/**
 * Name of the installer asset of a version on a platform (as produced by build-pkg.sh and electron-builder's NSIS
 * artifactName), or null when the platform has no installer.
 */
export function installerAssetName(platform: NodeJS.Platform, version: string): string | null {
  if (platform === 'darwin') return `Coday-${version}.pkg`
  if (platform === 'win32') return `Coday-Setup-${version}.exe`
  return null
}

interface Candidate {
  version: string
  isNewer: boolean
  rank: number[]
}

/** Version and ordering of a release tag within a channel, or null when the tag is not of that channel. */
function candidateOf(tag: string, channel: UpdateChannel): Candidate | null {
  if (channel.kind === 'workstream') {
    const match = WORKSTREAM_TAG.exec(tag)
    if (!match || match[1] !== channel.slug) return null
    const build = Number(match[2])
    return {
      version: `0.0.0-workstream-${channel.slug}.${build}`,
      isNewer: build > channel.build,
      rank: [build],
    }
  }
  const match = STABLE_TAG.exec(tag)
  if (!match) return null
  const parts = [Number(match[1]), Number(match[2]), Number(match[3])]
  return {
    version: `${parts[0]}.${parts[1]}.${parts[2]}`,
    isNewer: compareNumbers(parts, channel.parts) > 0,
    rank: parts,
  }
}

function compareNumbers(a: number[], b: number[]): number {
  for (let i = 0; i < Math.max(a.length, b.length); i++) {
    const diff = (a[i] ?? 0) - (b[i] ?? 0)
    if (diff !== 0) return diff
  }
  return 0
}

/**
 * Pick the newest release that is newer than the current version, belongs to its channel and carries the installer
 * of the platform. The installer is attached by CI only once the matching npm package is published, so a release
 * without it is never proposed.
 */
export function selectLatestUpdate(
  releases: GitHubRelease[],
  currentVersion: string,
  platform: NodeJS.Platform
): AvailableUpdate | null {
  const channel = parseUpdateChannel(currentVersion)
  if (!channel || !installerAssetName(platform, currentVersion)) return null

  let best: { update: AvailableUpdate; rank: number[] } | null = null
  for (const release of releases) {
    if (release.draft) continue
    const candidate = candidateOf(release.tag_name, channel)
    if (!candidate || !candidate.isNewer) continue
    const assetName = installerAssetName(platform, candidate.version)
    const asset = (release.assets ?? []).find((a) => a.name === assetName)
    if (!asset || !assetName) continue
    if (best && compareNumbers(candidate.rank, best.rank) <= 0) continue
    best = {
      rank: candidate.rank,
      update: {
        version: candidate.version,
        tag: release.tag_name,
        assetName,
        downloadUrl: asset.browser_download_url,
        ...(asset.size !== undefined ? { size: asset.size } : {}),
      },
    }
  }
  return best ? best.update : null
}

/**
 * Ask GitHub for the releases and return the newest update available for this app, or null.
 * Makes no network call when the version or the platform has no update channel.
 * @throws when GitHub cannot be reached or answers with an error
 */
export async function checkForUpdate(opts: {
  currentVersion: string
  platform?: NodeJS.Platform
  fetchFn?: typeof fetch
  url?: string
}): Promise<AvailableUpdate | null> {
  const platform = opts.platform ?? process.platform
  const fetchFn = opts.fetchFn ?? fetch
  const url = opts.url ?? RELEASES_API_URL

  if (!parseUpdateChannel(opts.currentVersion) || !installerAssetName(platform, opts.currentVersion)) {
    log('INFO', `checkForUpdate: no update channel for ${opts.currentVersion} on ${platform}, skipping`)
    return null
  }

  const res = await fetchFn(url, {
    headers: { Accept: 'application/vnd.github+json', 'User-Agent': 'Coday-Desktop' },
  })
  if (!res.ok) {
    throw new Error(`GitHub releases request failed: ${res.status}`)
  }
  const releases: unknown = await res.json()
  if (!Array.isArray(releases)) {
    throw new Error('GitHub releases response is not a list')
  }

  const update = selectLatestUpdate(releases as GitHubRelease[], opts.currentVersion, platform)
  log(
    'INFO',
    update
      ? `checkForUpdate: ${update.version} available (current ${opts.currentVersion})`
      : `checkForUpdate: ${opts.currentVersion} is up to date`
  )
  return update
}

/**
 * Download an installer to `destPath`, through a temporary `<destPath>.download` renamed on success.
 * @returns destPath
 * @throws on a failed request or write, leaving no partial file behind
 */
export async function downloadInstaller(opts: {
  url: string
  destPath: string
  fetchFn?: typeof fetch
}): Promise<string> {
  const fetchFn = opts.fetchFn ?? fetch
  const tmpPath = `${opts.destPath}.download`

  try {
    const res = await fetchFn(opts.url)
    if (!res.ok) {
      throw new Error(`Installer download failed: ${res.status}`)
    }
    if (!res.body) {
      throw new Error('Installer download failed: empty response')
    }
    await pipeline(Readable.fromWeb(res.body as any), fs.createWriteStream(tmpPath))
    fs.renameSync(tmpPath, opts.destPath)
    log('INFO', `downloadInstaller: saved ${opts.destPath}`)
    return opts.destPath
  } catch (error) {
    try {
      fs.unlinkSync(tmpPath)
    } catch (unlinkError) {
      if ((unlinkError as NodeJS.ErrnoException).code !== 'ENOENT') {
        log('WARN', `downloadInstaller: could not remove ${tmpPath}:`, unlinkError)
      }
    }
    throw error
  }
}
