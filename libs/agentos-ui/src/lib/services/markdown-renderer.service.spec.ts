import { TestBed } from '@angular/core/testing'
import { SafeHtml } from '@angular/platform-browser'
import { COPY_FEEDBACK_MS } from './clipboard.utils'
import {
  codeLineCount,
  COLLAPSE_CODE_MIN_LINES,
  expandEnclosingCodeBlock,
  MarkdownRenderOptions,
  MarkdownRendererService,
} from './markdown-renderer.service'

/** A fenced block of n lines (`line 1` .. `line n`). */
function fence(n: number): string {
  return '```\n' + Array.from({ length: n }, (_, i) => `line ${i + 1}`).join('\n') + '\n```'
}

describe('MarkdownRendererService code blocks', () => {
  let service: MarkdownRendererService
  let writeText: jest.Mock
  let host: HTMLElement

  function mount(markdown: string, options?: MarkdownRenderOptions): HTMLElement {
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

  describe('long code blocks', () => {
    const LONG = COLLAPSE_CODE_MIN_LINES + 1
    const block = (el: HTMLElement): HTMLElement => el.querySelector('.ds-md-code') as HTMLElement
    const toggle = (el: HTMLElement): HTMLElement | null => el.querySelector('.ds-md-code__toggle')

    it('counts source lines, without the trailing newline', () => {
      expect(codeLineCount('')).toBe(0)
      expect(codeLineCount('a')).toBe(1)
      expect(codeLineCount('a\n')).toBe(1)
      expect(codeLineCount('a\nb\n')).toBe(2)
    })

    it('leaves a block of the threshold size untouched, byte for byte', () => {
      const source = fence(COLLAPSE_CODE_MIN_LINES)
      const plain = mount(source).innerHTML
      const el = mount(source, { collapseLongCode: true })
      expect(el.innerHTML).toBe(plain)
      expect(block(el).classList.contains('ds-md-code--collapsible')).toBe(false)
      expect(toggle(el)).toBeNull()
    })

    it('collapses a longer block, with the toggle after the copy button', () => {
      const el = mount(fence(LONG), { collapseLongCode: true })
      expect(block(el).classList.contains('ds-md-code--collapsible')).toBe(true)
      expect(block(el).classList.contains('ds-md-code--expanded')).toBe(false)
      const button = el.querySelector('.ds-md-code > pre + button.ds-md-code__copy + button.ds-md-code__toggle')
      expect(button?.getAttribute('type')).toBe('button')
      expect(button?.getAttribute('aria-expanded')).toBe('false')
      expect(button?.textContent).toBe(`Show all ${LONG} lines`)
    })

    it('counts a trailing newline after the closing fence as no extra line', () => {
      const exact = mount(fence(LONG) + '\n', { collapseLongCode: true })
      expect(toggle(exact)?.textContent).toBe(`Show all ${LONG} lines`)
    })

    it('labels a block whose code ends with an empty line with the count of its source lines', () => {
      const el = mount(fence(LONG).replace(/\n```$/, '\n\n```'), { collapseLongCode: true })
      // marked renders the code text followed by one newline, which is not a line (see codeLineCount).
      const expected = codeLineCount(el.querySelector('pre')?.textContent ?? '')
      expect(expected).toBeGreaterThanOrEqual(LONG)
      expect(toggle(el)?.textContent).toBe(`Show all ${expected} lines`)
      expect(toggle(el)?.getAttribute('data-code-lines')).toBe(`${expected}`)
    })

    it('expands and collapses on click, updating aria-expanded and the label', async () => {
      const el = mount(fence(LONG), { collapseLongCode: true })
      await click(toggle(el) as HTMLElement)
      expect(block(el).classList.contains('ds-md-code--expanded')).toBe(true)
      expect(toggle(el)?.getAttribute('aria-expanded')).toBe('true')
      expect(toggle(el)?.textContent).toBe('Collapse')

      await click(toggle(el) as HTMLElement)
      expect(block(el).classList.contains('ds-md-code--expanded')).toBe(false)
      expect(toggle(el)?.getAttribute('aria-expanded')).toBe('false')
      expect(toggle(el)?.textContent).toBe(`Show all ${LONG} lines`)
    })

    it('does not collapse without the option, by default or when false', () => {
      for (const options of [undefined, { collapseLongCode: false }]) {
        const el = mount(fence(40), options)
        expect(block(el).classList.contains('ds-md-code--collapsible')).toBe(false)
        expect(toggle(el)).toBeNull()
      }
    })

    it('copies the full code of a collapsed block', async () => {
      const el = mount(fence(25), { collapseLongCode: true })
      await click(el.querySelector('.ds-md-code__copy .material-symbols-outlined') as HTMLElement)
      expect(writeText).toHaveBeenCalledWith(Array.from({ length: 25 }, (_, i) => `line ${i + 1}`).join('\n'))
    })

    it('collapses without a copy button, and the toggle still works', async () => {
      const el = mount(fence(LONG), { collapseLongCode: true, copyButton: false })
      expect(el.querySelector('.ds-md-code__copy')).toBeNull()
      await click(toggle(el) as HTMLElement)
      expect(block(el).classList.contains('ds-md-code--expanded')).toBe(true)
    })

    it('expands the collapsed block around a node, and only then', () => {
      const el = mount(fence(LONG), { collapseLongCode: true })
      const text = el.querySelector('code')?.firstChild as Node
      expect(expandEnclosingCodeBlock(text)).toBe(true)
      expect(block(el).classList.contains('ds-md-code--expanded')).toBe(true)
      expect(toggle(el)?.getAttribute('aria-expanded')).toBe('true')
      expect(expandEnclosingCodeBlock(text)).toBe(false)

      const outside = mount('plain text', { collapseLongCode: true }).firstChild
      expect(expandEnclosingCodeBlock(outside)).toBe(false)
      expect(expandEnclosingCodeBlock(null)).toBe(false)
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
