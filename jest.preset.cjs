const path = require('node:path')
const nxPreset = require('@nx/jest/preset').default

module.exports = {
  ...nxPreset,
  // CI only (validate.yml sets CI_TEST_REPORT_DIR): also write the failing tests to a file the workflow reports.
  ...(process.env.CI_TEST_REPORT_DIR
    ? { reporters: ['default', path.join(__dirname, 'tools/ci/jest-failure-reporter.cjs')] }
    : {}),
  testMatch: ['**/+(*.)+(spec|test).+(ts|js)?(x)'],
  transform: {
    '^.+\\.(ts|js|html)$': 'ts-jest',
  },
  moduleFileExtensions: ['ts', 'js', 'html'],
  coverageDirectory: `${process.env.NX_WORKSPACE_ROOT}/coverage/${process.env.NX_TASK_TARGET_PROJECT}`,
  coverageReporters: ['html'],

  // Exclude problematic directories
  modulePathIgnorePatterns: [
    '<rootDir>/dist/',
    '<rootDir>/.nx/',
    '<rootDir>/libs/.*/dist/',
  ],

  // Don't watch these directories
  watchPathIgnorePatterns: [
    '<rootDir>/dist/',
    '<rootDir>/.nx/',
  ],

  // Ignore test files that should not be run by Jest
  testPathIgnorePatterns: [
    '/node_modules/',
    '/dist/',
    '/.nx/',
    '.*\\.e2e-spec\\.(ts|js)',
    '/apps/client-e2e/',
  ],
}
