import { TestBed } from '@angular/core/testing'
import { SafeHtml } from '@angular/platform-browser'
import { TRUSTED_IMAGE_HOSTS } from '@whoz-oss/agentos-api-client'
import { MarkdownPipe } from '../pipes/markdown.pipe'
import { MarkdownRendererService, renderSanitizedMarkdown } from './markdown-renderer.service'

const unwrap = (value: SafeHtml | string): string =>
  typeof value === 'string'
    ? value
    : (value as SafeHtml & { changingThisBreaksApplicationSecurity: string }).changingThisBreaksApplicationSecurity

/** The markdown pipeline through marked and DOMPurify, as the chat and the inspect pages use it. */
describe('remote images in rendered markdown', () => {
  const ORIGIN = 'http://localhost'
  const render = (text: string, trustedImageHosts: string[] = []): HTMLElement => {
    const host = document.createElement('div')
    host.innerHTML = renderSanitizedMarkdown(text, { trustedImageHosts, origin: ORIGIN })
    return host
  }
  const blocked = (host: HTMLElement) => Array.from(host.querySelectorAll('.ds-md-image-blocked'))

  it('replaces a remote markdown image with a placeholder showing the alt text and the host', () => {
    const host = render('before ![Quarterly chart](https://img.example.com/q1.png) after')
    expect(host.querySelector('img')).toBeNull()
    expect(blocked(host)).toHaveLength(1)
    expect(blocked(host)[0]?.textContent).toBe('Quarterly chart (blocked: img.example.com)')
    expect(host.textContent?.trim()).toBe('before Quarterly chart (blocked: img.example.com) after')
  })

  it('keeps the image of an allowlisted host', () => {
    const host = render('![a](https://img.example.com/q1.png)', ['img.example.com'])
    expect(host.querySelector('img')?.getAttribute('src')).toBe('https://img.example.com/q1.png')
    expect(blocked(host)).toHaveLength(0)
  })

  it('matches a `*.` entry on subdomains only', () => {
    const trusted = ['*.example.com']
    expect(render('![a](https://img.example.com/a.png)', trusted).querySelector('img')).not.toBeNull()
    expect(blocked(render('![a](https://example.com/a.png)', trusted))).toHaveLength(1)
    expect(blocked(render('![a](https://example.com.other.test/a.png)', trusted))).toHaveLength(1)
  })

  it('keeps data: images and relative ones', () => {
    const host = render('![d](data:image/png;base64,AAAA) ![r](img/a.png) ![s](/assets/b.png)')
    expect(host.querySelectorAll('img')).toHaveLength(3)
    expect(blocked(host)).toHaveLength(0)
  })

  it('keeps an image of the app itself, and blocks the same path on another host', () => {
    const host = render(`![o](${ORIGIN}/assets/a.png) ![x](https://other.example/assets/a.png)`)
    expect(host.querySelectorAll('img')).toHaveLength(1)
    expect(blocked(host)).toHaveLength(1)
  })

  it('blocks a protocol-relative markdown image', () => {
    const host = render('![p](//img.example.com/x.png)')
    expect(host.querySelector('img')).toBeNull()
    expect(blocked(host)[0]?.textContent).toBe('p (blocked: img.example.com)')
  })

  it('blocks an image that is the content of a link, and keeps the link', () => {
    const host = render('[![badge](https://img.example.com/b.svg)](https://example.com/page)')
    expect(host.querySelector('img')).toBeNull()
    const link = host.querySelector('a')
    expect(link?.getAttribute('href')).toBe('https://example.com/page')
    expect(link?.querySelector('.ds-md-image-blocked')?.textContent).toBe('badge (blocked: img.example.com)')
  })

  it('never keeps a remote srcset candidate on an image, whichever of the sanitizer or the policy removes it', () => {
    for (const srcset of ['https://img.example.com/b.png 2x, a.png 1x', 'a.png 1x, https://img.example.com/b.png 2x']) {
      const host = render(`<img src="a.png" srcset="${srcset}" alt="s">`)
      expect(host.innerHTML).not.toContain('img.example.com/b.png')
      expect(host.querySelector('img[srcset]')).toBeNull()
    }
  })

  it('blocks a <picture> with a remote <source>, and leaves no <source> behind', () => {
    const host = render(
      '<picture><source srcset="https://img.example.com/b.webp" type="image/webp"><img src="a.png" alt="p"></picture>'
    )
    expect(host.querySelector('picture, source, img')).toBeNull()
    expect(blocked(host)).toHaveLength(1)
  })

  it("keeps a <picture> of the app's own images", () => {
    const host = render('<picture><source srcset="a.webp" type="image/webp"><img src="a.png" alt="p"></picture>')
    expect(host.querySelector('picture img')).not.toBeNull()
    expect(blocked(host)).toHaveLength(0)
  })

  it('blocks a remote image written with the separators a browser ignores', () => {
    const host = render('<img src="ht\ntps://img.example.com/a.png" alt="t">')
    expect(host.querySelector('img')).toBeNull()
    expect(blocked(host)).toHaveLength(1)
  })

  it('drops a remote background style and keeps the text', () => {
    const host = render('<p style="background:url(https://img.example.com/b.png)">text</p>')
    expect(host.querySelector('p')?.hasAttribute('style')).toBe(false)
    expect(host.textContent?.trim()).toBe('text')
  })

  it('never lets the hook outlive the call: a second rendering with other hosts is judged on its own', () => {
    const text = '![a](https://img.example.com/a.png)'
    expect(blocked(render(text))).toHaveLength(1)
    expect(blocked(render(text, ['img.example.com']))).toHaveLength(0)
    expect(blocked(render(text))).toHaveLength(1)
  })

  it('still strips scripts and event handlers, with and without images', () => {
    const host = render('<img src=x onerror=alert(1)> <script>alert(1)</script> ![a](https://img.example.com/a.png)')
    expect(host.querySelector('script')).toBeNull()
    expect(host.innerHTML).not.toContain('onerror')
  })

  it('leaves a text without image, links and code as it rendered before', () => {
    const host = render('# Title\n\nsome [link](https://example.com) and `code`\n\n```ts\nconst a = 1\n```')
    expect(host.querySelector('h1')?.textContent).toBe('Title')
    expect(host.querySelector('a[target="_blank"][rel="noopener noreferrer"]')).not.toBeNull()
    expect(host.querySelector('.ds-md-code pre code')?.textContent).toBe('const a = 1\n')
  })
})

describe('MarkdownRendererService remote images', () => {
  const TEXT = '![chart](https://img.example.com/q1.png)'

  it('trusts no host by default', () => {
    const html = unwrap(TestBed.inject(MarkdownRendererService).render(TEXT))
    expect(html).not.toContain('<img')
    expect(html).toContain('ds-md-image-blocked')
  })

  it('trusts the hosts the app was given', () => {
    TestBed.configureTestingModule({ providers: [{ provide: TRUSTED_IMAGE_HOSTS, useValue: ['img.example.com'] }] })
    const html = unwrap(TestBed.inject(MarkdownRendererService).render(TEXT))
    expect(html).toContain('<img')
    expect(html).not.toContain('ds-md-image-blocked')
  })

  it('lets a call ask for hosts of its own', () => {
    const html = unwrap(
      TestBed.inject(MarkdownRendererService).render(TEXT, { trustedImageHosts: ['img.example.com'] })
    )
    expect(html).toContain('<img')
  })
})

/** The pipe is the template face of the same pipeline: there is one sanitizer. */
describe('MarkdownPipe', () => {
  const SAMPLES = [
    '',
    '# Title\n\nparagraph with **bold**, a [link](https://example.com) and a [local](/x).',
    '```ts\nconst a = 1\n```',
    '| a | b |\n| - | - |\n| 1 | 2 |',
    'agentos://case/123e4567-e89b-12d3-a456-426614174000',
    '![remote](https://img.example.com/a.png) ![local](a.png) ![data](data:image/png;base64,AAAA)',
    '<img src=x onerror=alert(1)><script>alert(1)</script>',
  ]

  function pipe(hosts: string[] = []): MarkdownPipe {
    TestBed.configureTestingModule({ providers: [{ provide: TRUSTED_IMAGE_HOSTS, useValue: hosts }] })
    return TestBed.runInInjectionContext(() => new MarkdownPipe())
  }

  it.each(SAMPLES)('renders exactly what the renderer renders: %j', (text) => {
    // The pipe and the renderer share one instance of the pipeline: same links, code blocks, case references and images.
    const markdown = pipe()
    const renderer = TestBed.inject(MarkdownRendererService)
    expect(unwrap(markdown.transform(text))).toBe(unwrap(renderer.render(text)))
  })

  it('renders nothing for an empty or missing text', () => {
    const markdown = pipe()
    expect(unwrap(markdown.transform(null))).toBe('')
    expect(unwrap(markdown.transform(undefined))).toBe('')
    expect(unwrap(markdown.transform(''))).toBe('')
  })

  it('blocks remote images like the renderer, and trusts the same hosts', () => {
    const text = '![remote](https://img.example.com/a.png)'
    expect(unwrap(pipe().transform(text))).toContain('ds-md-image-blocked')
    TestBed.resetTestingModule()
    const trusting = pipe(['img.example.com'])
    expect(unwrap(trusting.transform(text))).toContain('<img')
  })
})
