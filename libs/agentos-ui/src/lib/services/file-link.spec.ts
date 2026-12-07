import {
  buildIdeUrl,
  escapeHtml,
  parseFileReference,
  projectPathOf,
  renderFileCodespan,
  resolveFilePath,
} from './file-link'

describe('parseFileReference', () => {
  it.each([
    ['src/a.ts', { path: 'src/a.ts' }],
    ['a/b.ts:42', { path: 'a/b.ts', line: 42 }],
    ['libs/x/y.component.ts:42', { path: 'libs/x/y.component.ts', line: 42 }],
    ['Case.kt:21', { path: 'Case.kt', line: 21 }],
    ['/abs/x.kt:10:5', { path: '/abs/x.kt', line: 10, column: 5 }],
    ['./x/y.md', { path: './x/y.md' }],
    ['../lib/z.ts:3', { path: '../lib/z.ts', line: 3 }],
    ['@scope/pkg/index.ts', { path: '@scope/pkg/index.ts' }],
    ['package.json', { path: 'package.json' }],
    ['build.gradle', { path: 'build.gradle' }],
    ['README.md', { path: 'README.md' }],
  ])('reads %s as a file reference', (text, expected) => {
    expect(parseFileReference(text)).toEqual(expected)
  })

  it.each([
    ['user.name'],
    ['foo'],
    ['foo.bar'],
    ['Node.js'],
    ['config.properties'],
    ['https://x.com/a.ts'],
    ['a b.ts'],
    ['npm run build'],
    ['application/json'],
    ['v1.2'],
    ['a/../b.ts'],
    ['../../a.ts'],
    ['a/./b.ts'],
    ['a//b.ts'],
    ['src/'],
    ['<script>alert(1)</script>'],
    ['a.ts<img src=x>'],
  ])('does not read %s as a file reference', (text) => {
    expect(parseFileReference(text)).toBeNull()
  })
})

describe('projectPathOf', () => {
  it('keeps a relative path, without its leading ./', () => {
    expect(projectPathOf('/work/app', 'src/a.ts')).toBe('src/a.ts')
    expect(projectPathOf('/work/app', './x/y.md')).toBe('x/y.md')
  })

  it('makes an absolute path inside the project relative to it', () => {
    expect(projectPathOf('/work/app', '/work/app/src/a.ts')).toBe('src/a.ts')
    expect(projectPathOf('/work/app/', '/work/app/src/a.ts')).toBe('src/a.ts')
  })

  it.each(['/etc/x.conf', '/work/a.ts', '/work/app-two/src/a.ts', '../other/a.ts'])(
    'is null outside the project: %s',
    (path) => {
      expect(projectPathOf('/work/app', path)).toBeNull()
    }
  )
})

describe('resolveFilePath', () => {
  it('joins the path to the project folder with exactly one slash', () => {
    expect(resolveFilePath('/work/app', 'src/a.ts')).toBe('/work/app/src/a.ts')
    expect(resolveFilePath('/work/app/', 'src/a.ts')).toBe('/work/app/src/a.ts')
  })
})

describe('buildIdeUrl', () => {
  const template = 'idea://open?file={file}&line={line}'

  it('URL-encodes the absolute path, including spaces and ampersands', () => {
    expect(buildIdeUrl(template, '/Users/ali/my project/src/a&b.ts', 42)).toBe(
      'idea://open?file=%2FUsers%2Fali%2Fmy%20project%2Fsrc%2Fa%26b.ts&line=42'
    )
  })

  it('defaults line and column to 1', () => {
    expect(buildIdeUrl('idea://open?file={file}&line={line}&column={column}', '/x.kt')).toBe(
      'idea://open?file=%2Fx.kt&line=1&column=1'
    )
  })

  it('fills the column when given', () => {
    expect(buildIdeUrl('idea://open?file={file}&line={line}&column={column}', '/x.kt', 10, 5)).toBe(
      'idea://open?file=%2Fx.kt&line=10&column=5'
    )
  })

  it('encodes a replacement pattern in the path instead of expanding it', () => {
    expect(buildIdeUrl(template, '/a$&b.kt', 1)).toBe('idea://open?file=%2Fa%24%26b.kt&line=1')
  })
})

describe('escapeHtml', () => {
  it('escapes markup characters so a span never becomes an element', () => {
    expect(escapeHtml(`<script>alert("x") & 'y'</script>`)).toBe(
      '&lt;script&gt;alert(&quot;x&quot;) &amp; &#39;y&#39;&lt;/script&gt;'
    )
  })
})

describe('renderFileCodespan', () => {
  it('renders a link around the code, with the path and no position for a bare reference', () => {
    expect(renderFileCodespan('src/a.ts', { path: 'src/a.ts' })).toBe(
      '<a class="agentos-file-link" href="#" data-file="src/a.ts" title="Open file"><code>src/a.ts</code></a>'
    )
  })

  it('adds the line and column data attributes when given', () => {
    expect(renderFileCodespan('/abs/x.kt:10:5', { path: '/abs/x.kt', line: 10, column: 5 })).toBe(
      '<a class="agentos-file-link" href="#" data-file="/abs/x.kt" data-line="10" data-column="5" ' +
        'title="Open file"><code>/abs/x.kt:10:5</code></a>'
    )
  })

  it('uses the escaped text as given, without escaping it again', () => {
    expect(renderFileCodespan('a&amp;b.ts:1', { path: 'a&b.ts', line: 1 })).toContain('<code>a&amp;b.ts:1</code>')
  })
})
