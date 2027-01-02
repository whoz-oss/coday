export default {
  displayName: 'exchange-preview',
  preset: '../../jest.preset.cjs',
  // The bridge sources run on a DOM: their specs run them on a jsdom document.
  testEnvironment: 'jsdom',
  transform: {
    '^.+\\.ts$': ['ts-jest', { tsconfig: '<rootDir>/tsconfig.spec.json' }],
  },
  moduleFileExtensions: ['ts', 'js', 'json'],
}
