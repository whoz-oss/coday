'use strict'

/**
 * Jest reporter for CI: writes the failing tests of a run to `<CI_TEST_REPORT_DIR>/jest/<project>.json`, so that
 * .github/scripts/report-test-failures.py can show them compactly (annotations, step summary, PR comment) instead of
 * leaving them buried in a long console log.
 *
 * Active only when CI_TEST_REPORT_DIR is set (see jest.preset.cjs), so a local run is unchanged. It never throws: a
 * reporting problem must not turn a green test run red, nor hide the real failure.
 */
const fs = require('node:fs')
const path = require('node:path')

class CiFailureReporter {
  onRunComplete(_contexts, results) {
    try {
      const dir = process.env.CI_TEST_REPORT_DIR
      if (!dir) return
      const root = process.env.GITHUB_WORKSPACE || process.cwd()
      const failures = []
      for (const suite of results.testResults) {
        const file = path.relative(root, suite.testFilePath)
        const failedTests = suite.testResults.filter((test) => test.status === 'failed')
        for (const test of failedTests) {
          failures.push({ name: test.fullName, file, message: (test.failureMessages || []).join('\n') })
        }
        // A suite that could not run at all (compile error, bad import) has no failed test, only a message.
        if (failedTests.length === 0 && suite.status === 'failed') {
          const message = (suite.testExecError && suite.testExecError.message) || suite.failureMessage || ''
          failures.push({ name: '(the suite failed to run)', file, message })
        }
      }
      if (failures.length === 0) return
      const project = process.env.NX_TASK_TARGET_PROJECT || 'unknown'
      const target = path.join(dir, 'jest')
      fs.mkdirSync(target, { recursive: true })
      fs.writeFileSync(
        path.join(target, `${project}.json`),
        JSON.stringify({
          project,
          totals: {
            tests: results.numTotalTests,
            failed: results.numFailedTests,
            suitesFailed: results.numFailedTestSuites,
          },
          failures,
        })
      )
    } catch (error) {
      console.warn('[ci-failure-reporter] could not write the failure report:', error)
    }
  }
}

module.exports = CiFailureReporter
