#!/usr/bin/env node
'use strict'

/**
 * Baseline guard: fails when tools/design-tokens/baseline.json gained an entry or a higher count compared with the
 * base branch. The debt can only go down (prune), never silently grow.
 *
 *   node tools/design-tokens/src/check-baseline.cjs --base origin/<base-branch>
 */

const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const path = require('node:path')
const { baselineGrowth } = require('./diff.cjs')

const BASELINE = 'tools/design-tokens/baseline.json'

function git(...args) {
  return execFileSync('git', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] })
}

function main() {
  const index = process.argv.indexOf('--base')
  const base = index === -1 ? undefined : process.argv[index + 1]
  if (!base || base.endsWith('/')) {
    console.error('Usage: check-baseline.cjs --base <ref> (e.g. origin/workstream/forge/master)')
    return 2
  }

  try {
    git('rev-parse', '--verify', '--quiet', `${base}^{commit}`)
  } catch {
    console.error(`Base ref '${base}' not found: cannot compare the baseline (failing closed).`)
    return 2
  }

  let before = null
  try {
    before = JSON.parse(git('show', `${base}:${BASELINE}`))
  } catch {
    // absent on the base: one-time seeding, passes (visible in review)
  }
  const file = path.join(process.cwd(), BASELINE)
  const after = fs.existsSync(file) ? JSON.parse(fs.readFileSync(file, 'utf8')) : null

  const grown = baselineGrowth(before, after)
  if (grown.length === 0) {
    console.log('Design token baseline did not grow.')
    return 0
  }
  console.error('The design token baseline must not grow. New or increased entries:')
  for (const entry of grown) console.error(`  ${entry.file} ${entry.rule}: ${entry.before} -> ${entry.after}`)
  console.error('Fix the violation instead of baselining it, or justify it with an eslint-disable comment.')
  return 1
}

process.exitCode = main()
