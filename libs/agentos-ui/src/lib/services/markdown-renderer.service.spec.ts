import { TestBed } from '@angular/core/testing'
import { SafeHtml } from '@angular/platform-browser'
import { COPY_FEEDBACK_MS } from './clipboard.utils'
import { MarkdownRenderOptions, MarkdownRendererService } from './markdown-renderer.service'

describe('MarkdownRendererService code blocks', () => {
  let service: MarkdownRendererService
  let writeText: jest.Mock
  let host: HTMLElement

  function mount(markdown: string, options?: { copyButton?: boolean }): HTMLElement {
    const html = service.render(markdown, options) as SafeHtml & { changingThisBreaksApplicationSecurity: string }
    host.innerHTML = html.changingThisBreaksApplicationSecurity
    return host
  }

  async function click(target: Element): Promise<void> {
    target.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    await Promise.resolve()
    await Promise.resolve()
  }

  beforeEach(() => {
    writeText = jest.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
    service = TestBed.inject(MarkdownRendererService)
    host = document.createElement('div')
    document.body.appendChild(host)
  })

  afterEach(() => {
    host.remove()
    jest.useRealTimers()
  })

  it('renders a fenced block as wrapper, pre/code and a copy button', () => {
    const el = mount('```ts\nconst a = 1\n```')
    const button = el.querySelector('.ds-md-code > pre + button.ds-md-code__copy')
    expect(el.querySelector('.ds-md-code > pre > code')?.textContent).toBe('const a = 1\n')
    expect(button?.getAttribute('type')).toBe('button')
    expect(button?.getAttribute('aria-label')).toBe('Copy code')
    expect(button?.querySelector('.material-icons')?.textContent).toBe('content_copy')
  })

  it('renders the wrapper without a button when the copy button is off', () => {
    const el = mount('```\ncode\n```', { copyButton: false })
    expect(el.querySelector('.ds-md-code > pre > code')?.textContent).toBe('code\n')
    expect(el.querySelector('button')).toBeNull()
  })

  it('honours the option per call, in either order', () => {
    const block = '```\ncode\n```'
    expect(mount(block, { copyButton: false }).querySelector('.ds-md-code__copy')).toBeNull()
    expect(mount(block).querySelector('.ds-md-code__copy')).not.toBeNull()
    expect(mount(block, { copyButton: true }).querySelector('.ds-md-code__copy')).not.toBeNull()
    expect(mount(block, { copyButton: false }).querySelector('.ds-md-code__copy')).toBeNull()
  })

  it('leaves inline code without a button', () => {
    const el = mount('use `npm test` here')
    expect(el.querySelector('code')?.textContent).toBe('npm test')
    expect(el.querySelector('.ds-md-code, .ds-md-code__copy')).toBeNull()
  })

  it('copies the exact code text, shows a check, then restores the icon', async () => {
    jest.useFakeTimers()
    const el = mount('```\nline 1\n  line 2\n```')
    const icon = el.querySelector('.ds-md-code__copy .material-icons') as HTMLElement
    await click(icon)
    expect(writeText).toHaveBeenCalledWith('line 1\n  line 2')
    expect(icon.textContent).toBe('check')
    jest.advanceTimersByTime(COPY_FEEDBACK_MS)
    expect(icon.textContent).toBe('content_copy')
  })

  it('does nothing for clicks elsewhere', async () => {
    const el = mount('```\ncode\n```\n\nplain')
    await click(el.querySelector('pre') as HTMLElement)
    await click(document.body)
    expect(writeText).not.toHaveBeenCalled()
  })
})

describe('MarkdownRendererService exchange links', () => {
  let service: MarkdownRendererService
  let host: HTMLElement

  function mount(markdown: string, options?: MarkdownRenderOptions): HTMLElement {
    const html = service.render(markdown, options) as SafeHtml & { changingThisBreaksApplicationSecurity: string }
    host.innerHTML = html.changingThisBreaksApplicationSecurity
    return host
  }

  const exchangeOn = { exchangeLinks: true }

  beforeEach(() => {
    service = TestBed.inject(MarkdownRendererService)
    host = document.createElement('div')
    document.body.appendChild(host)
  })

  afterEach(() => host.remove())

  it('renders a case: link as an in-app link carrying the scope and the path', () => {
    const anchor = mount('[report](case:docs/report.md)', exchangeOn).querySelector('a')!

    expect(anchor.classList.contains('agentos-exchange-link')).toBe(true)
    expect(anchor.getAttribute('href')).toBe('#')
    expect(anchor.getAttribute('data-exchange-scope')).toBe('case')
    expect(anchor.getAttribute('data-exchange-path')).toBe('docs/report.md')
    expect(anchor.getAttribute('title')).toBe('Open case:docs/report.md in the files panel')
    expect(anchor.textContent).toBe('report')
    expect(anchor.hasAttribute('target')).toBe(false)
    expect(anchor.querySelector('.external-link-icon')).toBeNull()
  })

  it('renders a namespace: link with the namespace scope', () => {
    const anchor = mount('[ref](namespace:ref/b.md)', exchangeOn).querySelector('a')!

    expect(anchor.getAttribute('data-exchange-scope')).toBe('namespace')
    expect(anchor.getAttribute('data-exchange-path')).toBe('ref/b.md')
    expect(anchor.getAttribute('title')).toBe('Open namespace:ref/b.md in the files panel')
  })

  it('reads a bare relative path as a file of the case', () => {
    const anchor = mount('[r](docs/report.md)', exchangeOn).querySelector('a')!

    expect(anchor.classList.contains('agentos-exchange-link')).toBe(true)
    expect(anchor.getAttribute('href')).toBe('#')
    expect(anchor.getAttribute('data-exchange-scope')).toBe('case')
    expect(anchor.getAttribute('data-exchange-path')).toBe('docs/report.md')
    expect(anchor.textContent).toBe('r')
  })

  it('keeps the formatting of the label', () => {
    const anchor = mount('[the **report**](case:docs/report.md)', exchangeOn).querySelector('a')!

    expect(anchor.querySelector('strong')?.textContent).toBe('report')
  })

  it('escapes a path with quotes: no injected attribute', () => {
    const el = mount('[x](case:a"onmouseover="alert.md)', exchangeOn)
    const anchor = el.querySelector('a')!

    expect(anchor.hasAttribute('onmouseover')).toBe(false)
    expect(anchor.getAttribute('data-exchange-path')).toBe('a"onmouseover="alert.md')
  })

  it('shows a link to a parent directory as plain text, with no anchor', () => {
    const el = mount('see [secret](../secret) and [other](case:a/../b.md)', exchangeOn)

    expect(el.querySelector('a')).toBeNull()
    expect(el.textContent).toContain('see secret and other')
  })

  it('leaves an external link as it is today', () => {
    const anchor = mount('[site](https://example.com)', exchangeOn).querySelector('a')!

    expect(anchor.getAttribute('href')).toBe('https://example.com')
    expect(anchor.getAttribute('target')).toBe('_blank')
    expect(anchor.querySelector('.external-link-icon')?.textContent).toBe('↗')
    expect(anchor.classList.contains('agentos-exchange-link')).toBe(false)
  })

  it('leaves an entity link, an absolute app path and a mailto as they are', () => {
    const el = mount('[me](#person=42) [case](/home?ns=1) [mail](mailto:a@b.c)', exchangeOn)

    expect(Array.from(el.querySelectorAll('a')).map((a) => a.getAttribute('href'))).toEqual([
      '#person=42',
      '/home?ns=1',
      'mailto:a@b.c',
    ])
    expect(el.querySelector('.agentos-exchange-link')).toBeNull()
  })

  it('does not turn a relative link into an exchange link by default (viewer and delegations)', () => {
    const anchor = mount('[r](docs/report.md)').querySelector('a')!

    expect(anchor.getAttribute('href')).toBe('docs/report.md')
    expect(anchor.classList.contains('agentos-exchange-link')).toBe(false)
    expect(anchor.hasAttribute('data-exchange-path')).toBe(false)
  })

  it('never emits a case: or namespace: href, with or without the option', () => {
    for (const options of [undefined, exchangeOn]) {
      const el = mount('[a](case:docs/a.md) [b](namespace:b.md)', options)
      for (const anchor of Array.from(el.querySelectorAll('a'))) {
        expect(anchor.getAttribute('href') ?? '').not.toMatch(/^(case|namespace):/)
      }
    }
  })
})
