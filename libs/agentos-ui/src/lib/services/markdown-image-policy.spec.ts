import {
  applyImagePolicy,
  blockRemoteImage,
  IMAGE_BLOCKED_CLASS,
  isTrustedImageHost,
  remoteHostOf,
  srcsetSources,
} from './markdown-image-policy'

const ORIGIN = 'https://coday.example.com'

/** A DOM built from HTML, with the policy applied to every element as the DOMPurify hook does. */
function apply(html: string, trustedImageHosts: string[] = []): HTMLElement {
  const doc = new DOMParser().parseFromString(`<body>${html}</body>`, 'text/html')
  for (const element of Array.from(doc.body.querySelectorAll('*'))) {
    if (element.isConnected) applyImagePolicy(element, { trustedImageHosts, origin: ORIGIN })
  }
  return doc.body
}

describe('isTrustedImageHost', () => {
  it('matches an exact host, in any case, and nothing else', () => {
    expect(isTrustedImageHost('img.example.com', ['img.example.com'])).toBe(true)
    expect(isTrustedImageHost('IMG.Example.com', ['img.example.com'])).toBe(true)
    expect(isTrustedImageHost('example.com', ['img.example.com'])).toBe(false)
    expect(isTrustedImageHost('other-img.example.com', ['img.example.com'])).toBe(false)
    expect(isTrustedImageHost('img.example.com.other.test', ['img.example.com'])).toBe(false)
  })

  it('matches the subdomains of a `*.` suffix, and neither the apex nor a look-alike', () => {
    const trusted = ['*.example.com']
    expect(isTrustedImageHost('img.example.com', trusted)).toBe(true)
    expect(isTrustedImageHost('a.b.example.com', trusted)).toBe(true)
    expect(isTrustedImageHost('example.com', trusted)).toBe(false)
    expect(isTrustedImageHost('.example.com', trusted)).toBe(false)
    expect(isTrustedImageHost('badexample.com', trusted)).toBe(false)
    expect(isTrustedImageHost('img.example.com.other.test', trusted)).toBe(false)
  })

  it('trusts nothing without an entry', () => {
    expect(isTrustedImageHost('img.example.com', [])).toBe(false)
  })
})

describe('remoteHostOf', () => {
  it.each([
    ['a relative path', 'img/a.png'],
    ['a root path', '/assets/a.png'],
    ['the same origin', `${ORIGIN}/a.png`],
    ['a data URL', 'data:image/png;base64,AAAA'],
    ['a blob URL', 'blob:https://coday.example.com/7b2c'],
    ['nothing', ''],
    ['blanks', '   '],
  ])('is null for %s', (_label, source) => {
    expect(remoteHostOf(source, ORIGIN)).toBeNull()
  })

  it.each([
    ['an http URL', 'http://img.example.com/a.png', 'img.example.com'],
    ['an https URL', 'https://img.example.com/a.png', 'img.example.com'],
    ['a protocol-relative URL', '//img.example.com/a.png', 'img.example.com'],
    ['a URL in upper case', 'HTTPS://IMG.EXAMPLE.COM/a.png', 'img.example.com'],
    ['a URL with a port', 'https://img.example.com:8443/a.png', 'img.example.com'],
    ['a URL with credentials', 'https://user:pw@img.example.com/a.png', 'img.example.com'],
    ['a URL with tabs inside, which a browser ignores', 'ht\ttps://img.ex\nample.com/a.png', 'img.example.com'],
    [
      'backslashes for slashes, which a browser reads as slashes',
      'https:\\\\img.example.com\\a.png',
      'img.example.com',
    ],
    ['a URL of another port of the same host', `${ORIGIN.replace('.com', '.com:9000')}/a.png`, 'coday.example.com'],
  ])('gives the host of %s', (_label, source, host) => {
    expect(remoteHostOf(source, ORIGIN)).toBe(host)
  })

  it('treats what cannot be read as remote, with no host: it is blocked, never allowed', () => {
    expect(remoteHostOf('http://', ORIGIN)).toBe('')
  })
})

describe('srcsetSources', () => {
  it('reads every candidate, with or without a descriptor', () => {
    expect(srcsetSources('a.png 1x, https://img.example.com/b.png 2x,//c.example.com/c.png')).toEqual([
      'a.png',
      'https://img.example.com/b.png',
      '//c.example.com/c.png',
    ])
  })

  it('reads a candidate split over lines, and none from an empty value', () => {
    expect(srcsetSources('a.png\n 480w,\n b.png\t800w')).toEqual(['a.png', 'b.png'])
    expect(srcsetSources('')).toEqual([])
    expect(srcsetSources(' , ')).toEqual([])
  })
})

describe('blockRemoteImage', () => {
  const blocked = (root: HTMLElement) => Array.from(root.querySelectorAll(`.${IMAGE_BLOCKED_CLASS}`))

  it('replaces a remote image with an inert placeholder that shows the alt text and the host', () => {
    const root = apply('<p>see <img src="https://img.example.com/a.png" alt="A chart" onerror="x()"> here</p>')
    expect(root.querySelector('img')).toBeNull()
    const [placeholder] = blocked(root)
    expect(placeholder?.tagName).toBe('SPAN')
    expect(placeholder?.textContent).toBe('A chart (blocked: img.example.com)')
    expect(placeholder?.getAttribute('role')).toBe('img')
    expect(placeholder?.getAttribute('aria-label')).toBe('A chart (blocked: img.example.com)')
    expect(placeholder?.children).toHaveLength(0)
    expect(root.querySelector('p')?.textContent).toBe('see A chart (blocked: img.example.com) here')
  })

  it('says "Image" when there is no alt text', () => {
    expect(blocked(apply('<img src="https://img.example.com/a.png">'))[0]?.textContent).toBe(
      'Image (blocked: img.example.com)'
    )
  })

  it('never turns the alt text into markup', () => {
    const root = apply('<img src="https://img.example.com/a.png" alt="&lt;script&gt;x()&lt;/script&gt;">')
    expect(root.querySelector('script')).toBeNull()
    expect(blocked(root)[0]?.textContent).toContain('<script>x()</script>')
  })

  it('keeps an image of a trusted host, exact or by suffix, and only those', () => {
    const html =
      '<img src="https://img.example.com/a.png"><img src="https://a.cdn.example.com/b.png"><img src="https://cdn.example.com/c.png">'
    const root = apply(html, ['img.example.com', '*.cdn.example.com'])
    expect(Array.from(root.querySelectorAll('img')).map((img) => img.getAttribute('src'))).toEqual([
      'https://img.example.com/a.png',
      'https://a.cdn.example.com/b.png',
    ])
    expect(blocked(root)[0]?.textContent).toContain('cdn.example.com')
    expect(blocked(root)).toHaveLength(1)
  })

  it('keeps the images of the app: relative, same-origin, data and blob', () => {
    const root = apply(
      `<img src="a.png"><img src="/b.png"><img src="${ORIGIN}/c.png"><img src="data:image/png;base64,AAAA"><img src="blob:${ORIGIN}/7b2c">`
    )
    expect(root.querySelectorAll('img')).toHaveLength(5)
    expect(blocked(root)).toHaveLength(0)
  })

  it('blocks a protocol-relative image', () => {
    const root = apply('<img src="//img.example.com/a.png" alt="x">')
    expect(root.querySelector('img')).toBeNull()
    expect(blocked(root)[0]?.textContent).toBe('x (blocked: img.example.com)')
  })

  it("blocks an image whose srcset has a remote candidate, even when its src is the app's own", () => {
    const root = apply('<img src="a.png" srcset="a.png 1x, https://img.example.com/b.png 2x" alt="s">')
    expect(root.querySelector('img')).toBeNull()
    expect(blocked(root)).toHaveLength(1)
  })

  it('keeps an image whose srcset candidates are all its own or trusted', () => {
    const root = apply('<img src="a.png" srcset="a.png 1x, https://img.example.com/b.png 2x">', ['img.example.com'])
    expect(root.querySelector('img')).not.toBeNull()
  })

  it('blocks the whole picture when one of its sources is remote, so that no source is left behind', () => {
    const root = apply(
      '<picture><source srcset="https://img.example.com/b.webp" type="image/webp"><img src="a.png" alt="p"></picture>'
    )
    expect(root.querySelector('picture')).toBeNull()
    expect(root.querySelector('source')).toBeNull()
    expect(root.querySelector('img')).toBeNull()
    expect(blocked(root)).toHaveLength(1)
  })

  it('blocks a picture whose image is remote and whose sources are not', () => {
    const root = apply('<picture><source srcset="a.webp"><img src="https://img.example.com/a.png"></picture>')
    expect(root.querySelector('picture')).toBeNull()
    expect(blocked(root)).toHaveLength(1)
  })

  it("keeps a picture that only names the app's own images", () => {
    const root = apply('<picture><source srcset="a.webp"><img src="a.png"></picture>')
    expect(root.querySelector('picture img')).not.toBeNull()
  })

  it('blocks an image inside a link, and keeps the link', () => {
    const root = apply('<a href="https://example.com/page"><img src="https://img.example.com/a.png" alt="badge"></a>')
    expect(root.querySelector('img')).toBeNull()
    expect(root.querySelector('a')?.getAttribute('href')).toBe('https://example.com/page')
    expect(root.querySelector('a')?.textContent).toBe('badge (blocked: img.example.com)')
  })

  it('reports whether it replaced the image', () => {
    const doc = new DOMParser().parseFromString(
      '<body><img id="r" src="https://img.example.com/a.png"><img id="l" src="a.png"></body>',
      'text/html'
    )
    const policy = { trustedImageHosts: [], origin: ORIGIN }
    expect(blockRemoteImage(doc.getElementById('l')!, policy)).toBe(false)
    expect(blockRemoteImage(doc.getElementById('r')!, policy)).toBe(true)
  })
})

describe('the other ways to load a picture', () => {
  it('drops a remote poster, background, media source and image input, and keeps the element', () => {
    const root = apply(
      '<video id="v" src="https://m.example.com/a.mp4" poster="https://m.example.com/p.png"></video>' +
        '<table id="t" background="https://m.example.com/bg.png"></table>' +
        '<input id="i" type="image" src="https://m.example.com/b.png">' +
        '<audio id="a" src="https://m.example.com/a.mp3"></audio>'
    )
    for (const [id, attribute] of [
      ['v', 'src'],
      ['v', 'poster'],
      ['t', 'background'],
      ['i', 'src'],
      ['a', 'src'],
    ] as const) {
      expect(root.querySelector(`#${id}`)).not.toBeNull()
      expect(root.querySelector(`#${id}`)?.hasAttribute(attribute)).toBe(false)
    }
  })

  it("keeps what is the app's own or trusted", () => {
    const root = apply('<video id="v" src="/a.mp4" poster="https://m.example.com/p.png"></video>', ['m.example.com'])
    expect(root.querySelector('#v')?.getAttribute('src')).toBe('/a.mp4')
    expect(root.querySelector('#v')?.getAttribute('poster')).toBe('https://m.example.com/p.png')
  })

  it.each([
    ['url()', 'background:url(https://m.example.com/a.png)'],
    ['url() with a space', 'background: URL (https://m.example.com/a.png)'],
    ['image-set()', "background-image:image-set('https://m.example.com/a.png' 1x)"],
    ['an import', "@import 'https://m.example.com/a.css'"],
    ['url() of the app itself, which is not worth the risk', 'background:url(a.png)'],
  ])('drops a style that loads through %s', (_label, style) => {
    const root = apply(`<p id="p" style="${style}">x</p>`)
    expect(root.querySelector('#p')?.hasAttribute('style')).toBe(false)
    expect(root.querySelector('#p')?.textContent).toBe('x')
  })

  it('keeps a style that loads nothing', () => {
    expect(apply('<p id="p" style="color: red; margin: 0">x</p>').querySelector('#p')?.getAttribute('style')).toBe(
      'color: red; margin: 0'
    )
  })
})
