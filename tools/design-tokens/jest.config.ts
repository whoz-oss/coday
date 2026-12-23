export default {
  displayName: 'design-tokens',
  preset: '../../jest.preset.cjs',
  testEnvironment: 'node',
  transform: {
    '^.+\\.ts$': ['ts-jest', { tsconfig: '<rootDir>/tsconfig.spec.json' }],
  },
  moduleFileExtensions: ['ts', 'js', 'cjs', 'json'],
  coverageDirectory: '../../coverage/tools/design-tokens',
}
