'use strict'

const fs = require('node:fs')
const path = require('node:path')

/** Nx project name of a repository file: `apps/<dir>` / `libs/<dir>` -> `name` of its project.json (fallback: <dir>). */
function createProjectResolver(root) {
  const cache = new Map()
  return (file) => {
    const [scope, directory] = file.split('/')
    if (!directory || (scope !== 'apps' && scope !== 'libs')) return '(other)'
    const key = `${scope}/${directory}`
    if (!cache.has(key)) {
      let name = directory
      try {
        name = JSON.parse(fs.readFileSync(path.join(root, scope, directory, 'project.json'), 'utf8')).name ?? directory
      } catch {
        // no project.json: the directory name is the best label
      }
      cache.set(key, name)
    }
    return cache.get(key)
  }
}

function toPosix(file) {
  return file.split(path.sep).join('/')
}

function markdownReport(projects, undefinedTokens) {
  const rules = [...new Set(Object.values(projects).flatMap((byRule) => Object.keys(byRule)))].sort()
  const lines = ['## Design token debt (report mode)', '']
  if (rules.length === 0) {
    lines.push('No violation.')
  } else {
    lines.push(`| Project | ${rules.join(' | ')} | Total |`, `| --- | ${rules.map(() => '---').join(' | ')} | --- |`)
    const cell = (value) => (value ? `${value.total} (baseline ${value.baseline}, new ${value.new})` : '0')
    for (const project of Object.keys(projects).sort()) {
      const byRule = projects[project]
      const total = Object.values(byRule).reduce((sum, value) => sum + value.total, 0)
      lines.push(`| ${project} | ${rules.map((rule) => cell(byRule[rule])).join(' | ')} | ${total} |`)
    }
  }
  if (undefinedTokens.length > 0) {
    lines.push('', `Undefined tokens (${undefinedTokens.length}): ${undefinedTokens.map((token) => `\`${token}\``).join(', ')}`)
  }
  return lines.join('\n') + '\n'
}

module.exports = { createProjectResolver, toPosix, markdownReport }
