'use strict'

/**
 * Pure logic of the design-token report and of the baseline guard (no I/O, unit-tested).
 *
 * Baseline format = ESLint bulk suppressions: { "<posix path>": { "<rule>": { "count": n } } }.
 * ESLint's own rule (suppressions-service.js): a file/rule is suppressed only when violations <= count; over the
 * count, ALL its violations are reported. The CLI applies it, not the Node API, so it is applied here the same way.
 */

/**
 * @param {{ filePath: string, messages: { ruleId: string | null, severity: number }[] }[]} results `filePath` relative, posix
 * @param {Record<string, Record<string, { count: number }>>} baseline
 * @returns {{ file: string, rule: string, total: number, baseline: number, new: number }[]}
 */
function applyBaseline(results, baseline = {}) {
  const rows = []
  for (const result of results) {
    const totals = new Map()
    for (const message of result.messages) {
      if (message.ruleId && message.severity === 2) totals.set(message.ruleId, (totals.get(message.ruleId) ?? 0) + 1)
    }
    for (const [rule, total] of totals) {
      const allowed = baseline[result.filePath]?.[rule]?.count ?? 0
      const covered = total <= allowed
      rows.push({ file: result.filePath, rule, total, baseline: covered ? total : 0, new: covered ? 0 : total })
    }
  }
  return rows
}

/**
 * @param {ReturnType<typeof applyBaseline>} rows
 * @param {(file: string) => string} projectOf Nx project name of a file
 * @returns {Record<string, Record<string, { total: number, baseline: number, new: number }>>} project -> rule -> counts
 */
function groupByProject(rows, projectOf) {
  const projects = {}
  for (const row of rows) {
    const project = projectOf(row.file)
    const byRule = (projects[project] ??= {})
    const cell = (byRule[row.rule] ??= { total: 0, baseline: 0, new: 0 })
    cell.total += row.total
    cell.baseline += row.baseline
    cell.new += row.new
  }
  return projects
}

/**
 * Report mode (default) never fails on violations; `--fail-on-new` fails when something is not covered by the baseline.
 * 2 is reserved for a crash or a parse failure, so a broken tool is visible.
 */
function exitCode({ rows, failOnNew = false, crashed = false }) {
  if (crashed) return 2
  if (failOnNew && rows.some((row) => row.new > 0)) return 1
  return 0
}

/**
 * What the committed baseline gained compared with the base branch: a new file/rule entry or a higher count.
 * A baseline absent on the base side (`before` null) is the one-time seeding: it passes, visible in review.
 * @returns {{ file: string, rule: string, before: number, after: number }[]}
 */
function baselineGrowth(before, after) {
  if (before == null || after == null) return []
  const grown = []
  for (const [file, rules] of Object.entries(after)) {
    for (const [rule, entry] of Object.entries(rules)) {
      const previous = before[file]?.[rule]?.count ?? 0
      if (entry.count > previous) grown.push({ file, rule, before: previous, after: entry.count })
    }
  }
  return grown
}

module.exports = { applyBaseline, groupByProject, exitCode, baselineGrowth }
