#!/usr/bin/env node
'use strict'

/**
 * Design-token report: lints every SCSS of apps/ and libs/ with eslint.design-tokens.config.mjs and prints the
 * violations per Nx project and per rule, split into baseline (known debt) and new.
 *
 *   node tools/design-tokens/src/report.cjs [--json <path>] [--fail-on-new]
 *
 * Report mode (default) never fails on violations. `--fail-on-new` is the DS 02 switch. Exit 2 = tool crash.
 */

const fs = require('node:fs')
const path = require('node:path')
const { ESLint } = require('eslint')
const { applyBaseline, groupByProject, exitCode } = require('./diff.cjs')
const { createProjectResolver, toPosix, markdownReport } = require('./report-helpers.cjs')

const BASELINE = path.join('tools', 'design-tokens', 'baseline.json')
const PATTERNS = ['apps/**/*.scss', 'libs/**/*.scss']

function parseArguments(argv) {
  const options = { failOnNew: false, json: null }
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--fail-on-new') options.failOnNew = true
    else if (argv[i] === '--json') options.json = argv[++i]
    else throw new Error(`Unknown argument: ${argv[i]}`)
  }
  return options
}

async function main() {
  const options = parseArguments(process.argv.slice(2))
  const root = process.cwd()
  const baselineFile = path.join(root, BASELINE)
  const baseline = fs.existsSync(baselineFile) ? JSON.parse(fs.readFileSync(baselineFile, 'utf8')) : {}

  const eslint = new ESLint({ cwd: root, overrideConfigFile: path.join(root, 'eslint.design-tokens.config.mjs') })
  const lintResults = await eslint.lintFiles(PATTERNS)

  const results = lintResults.map((result) => ({
    filePath: toPosix(path.relative(root, result.filePath)),
    messages: result.messages,
  }))

  const fatal = results.flatMap((result) =>
    result.messages.filter((message) => message.fatal).map((message) => `${result.filePath}: ${message.message}`)
  )
  if (fatal.length > 0) {
    console.error(`Design token lint could not parse ${fatal.length} file(s):\n${fatal.join('\n')}`)
    return exitCode({ rows: [], crashed: true })
  }

  const rows = applyBaseline(results, baseline)
  const projects = groupByProject(rows, createProjectResolver(root))
  const undefinedTokens = [
    ...new Set(
      results
        .flatMap((result) => result.messages)
        .filter((message) => message.ruleId === 'design-tokens/no-undefined-token')
        .map((message) => /`(--[^`]+)`/.exec(message.message)?.[1])
        .filter(Boolean)
    ),
  ].sort()

  const markdown = markdownReport(projects, undefinedTokens)
  process.stdout.write(markdown)
  if (process.env.GITHUB_STEP_SUMMARY) fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY, markdown)
  if (options.json) {
    fs.writeFileSync(options.json, JSON.stringify({ projects, undefinedTokens, rows }, null, 2) + '\n')
  }

  return exitCode({ rows, failOnNew: options.failOnNew })
}

main().then(
  (code) => {
    process.exitCode = code
  },
  (error) => {
    console.error(error)
    process.exitCode = 2
  }
)
