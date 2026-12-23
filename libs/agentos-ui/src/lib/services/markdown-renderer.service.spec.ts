import { TestBed } from '@angular/core/testing'
import { SafeHtml } from '@angular/platform-browser'
import { COPY_FEEDBACK_MS } from './clipboard.utils'
import { MarkdownRendererService } from './markdown-renderer.service'

describe('MarkdownRendererService code blocks', () => {
  let service: MarkdownRendererService
  let writeText: jest.Mock
  let host: HTMLElement

  function mount(markdown: string, options?: { copyButton?: boolean; highlightCode?: boolean }): HTMLElement {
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
    expect(button?.querySelector('.material-symbols-outlined')?.textContent).toBe('content_copy')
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
    const icon = el.querySelector('.ds-md-code__copy .material-symbols-outlined') as HTMLElement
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

  describe('syntax highlighting', () => {
    const SQL = 'SELECT u.name\nFROM users u\nWHERE u.active = 1\nGROUP BY u.name\nORDER BY u.name'

    function html(markdown: string, options?: { highlightCode?: boolean }): string {
      const safe = service.render(markdown, options) as SafeHtml & { changingThisBreaksApplicationSecurity: string }
      return safe.changingThisBreaksApplicationSecurity
    }

    it('highlights a declared language inside the usual wrapper, block and copy button', () => {
      const el = mount('```ts\nconst a = 1\n```', { highlightCode: true })
      const code = el.querySelector('.ds-md-code > pre.agentos-chat-code-block > code.language-ts')

      expect(code?.querySelector('span.hljs-keyword')).not.toBeNull()
      expect(el.querySelector('.ds-md-code > pre + button.ds-md-code__copy')).not.toBeNull()
    })

    it('highlights a block without language when the detection is confident, and says which', () => {
      const el = mount(`\`\`\`\n${SQL}\n\`\`\``, { highlightCode: true })

      expect(el.querySelector('code.language-sql span[class^="hljs"]')).not.toBeNull()
    })

    it('keeps a short block without language plain', () => {
      const el = mount('```\nSELECT 1\n```', { highlightCode: true })

      expect(el.querySelector('span[class^="hljs"]')).toBeNull()
      expect(el.querySelector('code')?.hasAttribute('class')).toBe(false)
    })

    it.each(['text', 'plaintext', 'txt', 'foobar'])('keeps a %s block exactly as without highlighting', (lang) => {
      const markdown = `\`\`\`${lang}\nconst a = 1\n\`\`\``

      expect(html(markdown, { highlightCode: true })).toBe(html(markdown))
      expect(mount(markdown, { highlightCode: true }).querySelector('span[class^="hljs"]')).toBeNull()
    })

    it('does not change the text of the block', () => {
      for (const markdown of ['```ts\nconst a = "x" // note\n```', `\`\`\`\n${SQL}\n\`\`\``]) {
        const plain = mount(markdown).querySelector('pre')?.textContent
        const highlighted = mount(markdown, { highlightCode: true }).querySelector('pre')?.textContent

        expect(highlighted).toBe(plain)
      }
    })

    it('copies the exact original code of a highlighted block', async () => {
      const el = mount('```ts\nconst a = 1\n  return a\n```', { highlightCode: true })

      await click(el.querySelector('.ds-md-code__copy .material-symbols-outlined') as HTMLElement)

      expect(writeText).toHaveBeenCalledWith('const a = 1\n  return a')
    })

    it('renders byte-identical markup when the option is off or absent', () => {
      const markdown = '```ts\nconst a = 1\n```\n\n```\nplain\n```'

      expect(html(markdown, { highlightCode: false })).toBe(html(markdown))
      expect(html(markdown)).not.toContain('hljs')
    })

    it('honours the option per call, with or without the copy button', () => {
      const block = '```ts\nconst a = 1\n```'

      expect(mount(block, { highlightCode: true, copyButton: false }).querySelector('.hljs-keyword')).not.toBeNull()
      expect(mount(block, { highlightCode: true, copyButton: false }).querySelector('button')).toBeNull()
      expect(mount(block).querySelector('.hljs-keyword')).toBeNull()
      expect(mount(block, { highlightCode: true }).querySelector('.hljs-keyword')).not.toBeNull()
    })

    it('escapes HTML characters of the code: they stay text', () => {
      const el = mount('```html\n<div>&amp;</div>\n```', { highlightCode: true })

      expect(el.querySelector('code')?.textContent).toBe('<div>&amp;</div>\n')
      expect(el.querySelector('code div')).toBeNull()
    })

    it('leaves inline code alone', () => {
      const el = mount('use `const a = 1` here', { highlightCode: true })

      expect(el.querySelector('code')?.innerHTML).toBe('const a = 1')
    })
  })

  describe('case references', () => {
    const ID = '0b6f3f5e-3c1a-4a43-9a6e-7d0c5b1f2a11'

    it('renders a bare reference as an internal anchor labelled with the placeholder', () => {
      const anchor = mount(`See agentos://case/${ID} for details`).querySelector('a') as HTMLAnchorElement

      expect(anchor.getAttribute('href')).toBe(`/home?case=${ID}`)
      expect(anchor.getAttribute('data-case-ref')).toBe(ID)
      expect(anchor.getAttribute('data-case-label')).toBe('auto')
      expect(anchor.getAttribute('title')).toBe(`agentos://case/${ID}`)
      expect(anchor.classList.contains('agentos-case-ref')).toBe(true)
      expect(anchor.textContent).toBe('Case 0b6f3f5e')
      expect(anchor.hasAttribute('target')).toBe(false)
      expect(anchor.querySelector('.external-link-icon')).toBeNull()
    })

    it('keeps the label of a markdown link, marked as its own', () => {
      const anchor = mount(`See [the billing case](agentos://case/${ID})`).querySelector('a') as HTMLAnchorElement

      expect(anchor.getAttribute('href')).toBe(`/home?case=${ID}`)
      expect(anchor.getAttribute('data-case-ref')).toBe(ID)
      expect(anchor.getAttribute('data-case-label')).toBe('own')
      expect(anchor.textContent).toBe('the billing case')
    })

    it('treats a markdown link whose label is the reference itself as a bare one', () => {
      const anchor = mount(`[agentos://case/${ID}](agentos://case/${ID})`).querySelector('a') as HTMLAnchorElement

      expect(anchor.getAttribute('data-case-label')).toBe('auto')
      expect(anchor.textContent).toBe('Case 0b6f3f5e')
    })

    it('reads the scheme in any case and writes the id in lower case', () => {
      const anchor = mount(`AGENTOS://CASE/${ID.toUpperCase()}`).querySelector('a') as HTMLAnchorElement

      expect(anchor.getAttribute('data-case-ref')).toBe(ID)
    })

    it('leaves a reference inside inline code or a fenced block as text', () => {
      const el = mount(`\`agentos://case/${ID}\`\n\n\`\`\`\nagentos://case/${ID}\n\`\`\``)

      expect(el.querySelector('a')).toBeNull()
      expect(el.textContent).toContain(`agentos://case/${ID}`)
    })

    it('leaves an invalid reference as text, without a link', () => {
      for (const text of ['agentos://case/x', `agentos://case/${ID}/more`, `agentos://namespace/${ID}`]) {
        const el = mount(`see ${text} here`)
        expect(el.querySelector('a[data-case-ref]')).toBeNull()
        expect(el.querySelector('a[href]')).toBeNull()
      }
    })

    it('keeps target=_blank on an external link next to a reference', () => {
      const el = mount(`[docs](https://example.org/x) and agentos://case/${ID}`)

      const external = el.querySelector('a[href="https://example.org/x"]') as HTMLAnchorElement
      expect(external.getAttribute('target')).toBe('_blank')
      expect(external.hasAttribute('data-case-ref')).toBe(false)
      expect(el.querySelector('a[data-case-ref]')?.hasAttribute('target')).toBe(false)
    })
  })
})
