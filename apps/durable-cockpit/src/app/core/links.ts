/** "https://github.com/org/repo/pull/42" → 42. */
export function pullRequestNumber(url: string): number | undefined {
  const match = /\/pull\/(\d+)/.exec(url)
  return match ? Number(match[1]) : undefined
}
