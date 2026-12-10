import { linkify } from './linkify'

describe('linkify', () => {
  it('keeps plain text as one segment', () => {
    expect(linkify('Nothing to open here.')).toEqual([{ text: 'Nothing to open here.' }])
    expect(linkify('')).toEqual([])
  })

  it('links a markdown link and a bare URL, keeping the text around them', () => {
    expect(linkify('Plan in [the PR](https://github.com/o/r/pull/7), see https://example.com/doc now')).toEqual([
      { text: 'Plan in ' },
      { text: 'the PR', href: 'https://github.com/o/r/pull/7' },
      { text: ', see ' },
      { text: 'https://example.com/doc', href: 'https://example.com/doc' },
      { text: ' now' },
    ])
  })

  it('leaves the sentence punctuation after a bare URL out of the link', () => {
    expect(linkify('Read https://example.com/a.')).toEqual([
      { text: 'Read ' },
      { text: 'https://example.com/a', href: 'https://example.com/a' },
      { text: '.' },
    ])
  })

  it('never links anything but http and https', () => {
    for (const dangerous of [
      '[x](javascript:alert(1))',
      'javascript:alert(1)',
      '[x](data:text/html,hi)',
      '[x](ftp://host/f)',
    ]) {
      expect(linkify(dangerous).every((segment) => segment.href === undefined)).toBe(true)
    }
  })

  it('does not turn markup into anything but text', () => {
    const [segment] = linkify('<img src=x onerror=alert(1)>')
    expect(segment).toEqual({ text: '<img src=x onerror=alert(1)>' })
  })
})
