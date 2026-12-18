#!/usr/bin/env node
// Writes version.json at the root of the client build, so that a running client can detect a newer deployment.
//
// Output: { "version": "3.56.0", "build": "3.56.0+a1b2c3d" }
//   version  the client package version, displayed to the user
//   build    version + short commit hash (or a UTC timestamp when git is unavailable); the only value compared
//
// Usage: node scripts/write-client-version.mjs [--package apps/client/package.json] [--out apps/client/dist/browser]
// Paths are resolved from the current working directory (the workspace root when run by Nx).
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { spawnSync } from 'node:child_process'

function readOption(name, fallback) {
  const index = process.argv.indexOf(`--${name}`)
  return index >= 0 && process.argv[index + 1] ? process.argv[index + 1] : fallback
}

function fail(message) {
  console.error(`write-client-version: ${message}`)
  process.exit(1)
}

function utcTimestamp() {
  return new Date()
    .toISOString()
    .replace(/\.\d+Z$/, '')
    .replace(/[-:T]/g, '')
}

function buildId() {
  const result = spawnSync('git', ['rev-parse', '--short', 'HEAD'], { cwd: process.cwd(), encoding: 'utf8' })
  const hash = result.status === 0 ? (result.stdout ?? '').trim() : ''
  return hash || utcTimestamp()
}

const packagePath = resolve(process.cwd(), readOption('package', 'apps/client/package.json'))
const outDir = resolve(process.cwd(), readOption('out', 'apps/client/dist/browser'))

let version
try {
  version = JSON.parse(readFileSync(packagePath, 'utf8')).version
} catch (error) {
  fail(`cannot read ${packagePath}: ${error.message}`)
}
if (typeof version !== 'string' || !version) {
  fail(`no version in ${packagePath}`)
}

const content = { version, build: `${version}+${buildId()}` }
mkdirSync(outDir, { recursive: true })
writeFileSync(resolve(outDir, 'version.json'), JSON.stringify(content, null, 2) + '\n')
console.log(`write-client-version: ${content.build}`)
