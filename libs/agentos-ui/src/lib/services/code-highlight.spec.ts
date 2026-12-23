import { AUTO_DETECT_MAX_CHARS, AUTO_DETECT_MAX_LINES, highlightCode } from './code-highlight'

const SQL = [
  'SELECT u.name, COUNT(o.id) AS orders',
  'FROM users u',
  'LEFT JOIN orders o ON o.user_id = u.id',
  'WHERE u.active = 1',
  'GROUP BY u.name',
  'ORDER BY orders DESC',
].join('\n')

const PYTHON = [
  'import os',
  '',
  'def read(self, path):',
  '    if path is None:',
  '        return None',
  '    elif not os.path.exists(path):',
  '        raise ValueError(path)',
  '    return open(path).read()',
].join('\n')

const PROSE = ['Lorem ipsum dolor sit amet', 'consectetur adipiscing elit', 'sed eiusmod tempor incididunt'].join('\n')

describe('highlightCode', () => {
  describe('declared language', () => {
    it('highlights a registered language and keeps the declared word', () => {
      const result = highlightCode('const a = 1', 'ts')

      expect(result?.language).toBe('ts')
      expect(result?.html).toContain('hljs-keyword')
    })

    it('accepts an alias of a grammar', () => {
      const result = highlightCode('echo hi', 'sh')

      expect(result?.language).toBe('sh')
      expect(result?.html).toMatch(/hljs-(keyword|built_in)/)
    })

    it('uses the first word of an info string', () => {
      const result = highlightCode('const a = 1', 'ts title=a.ts')

      expect(result?.language).toBe('ts')
      expect(result?.html).toContain('hljs-keyword')
    })

    it('reads the language in any case', () => {
      expect(highlightCode('const a = 1', 'TS')?.html).toContain('hljs-keyword')
    })

    it('escapes the source: its text content is exactly the code', () => {
      const code = '<div class="a">&amp;</div>'
      const html = highlightCode(code, 'html')?.html as string
      const probe = document.createElement('div')
      probe.innerHTML = html

      expect(probe.textContent).toBe(code)
      expect(probe.querySelector('div')).toBeNull()
    })

    it('highlights even when the code is short, since the language is declared', () => {
      expect(highlightCode('x', 'ts')).not.toBeNull()
    })
  })

  describe('plain blocks', () => {
    it.each(['text', 'plaintext', 'txt', 'TEXT'])('keeps %s plain', (lang) => {
      expect(highlightCode('const a = 1', lang)).toBeNull()
    })

    it('keeps an unknown declared language plain', () => {
      expect(highlightCode('const a = 1', 'foobar')).toBeNull()
    })
  })

  describe('auto-detection', () => {
    it('highlights a confident multi-line snippet with the detected language', () => {
      const sql = highlightCode(SQL, undefined)
      const python = highlightCode(PYTHON, '')

      expect(sql?.language).toBe('sql')
      expect(sql?.html).toContain('hljs-keyword')
      expect(python?.language).toBe('python')
    })

    it('keeps a block of one or two lines plain', () => {
      expect(highlightCode('SELECT * FROM users', undefined)).toBeNull()
      expect(highlightCode('SELECT *\nFROM users', undefined)).toBeNull()
    })

    it('keeps ambiguous prose of several lines plain', () => {
      expect(highlightCode(PROSE, undefined)).toBeNull()
    })

    it('keeps a block above the line bound plain', () => {
      const long = Array.from({ length: AUTO_DETECT_MAX_LINES + 1 }, () => 'const a = 1').join('\n')

      expect(highlightCode(long, undefined)).toBeNull()
    })

    it('keeps a block above the character bound plain', () => {
      const wide = Array.from({ length: 10 }, () => `const a = 1 // ${'x'.repeat(2_100)}`).join('\n')

      expect(wide.length).toBeGreaterThan(AUTO_DETECT_MAX_CHARS)
      expect(highlightCode(wide, undefined)).toBeNull()
    })
  })

  describe('failure', () => {
    it('falls back to a plain block instead of throwing', () => {
      expect(() => highlightCode(null as unknown as string, undefined)).not.toThrow()
      expect(highlightCode(null as unknown as string, undefined)).toBeNull()
    })
  })
})
