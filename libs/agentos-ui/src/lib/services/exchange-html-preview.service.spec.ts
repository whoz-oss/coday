import { TestBed } from '@angular/core/testing'
import { ExchangeHtmlPreviewService, HTML_PREVIEW_URL_TTL_MS } from './exchange-html-preview.service'

describe('ExchangeHtmlPreviewService', () => {
  const original = { create: URL.createObjectURL, revoke: URL.revokeObjectURL }

  afterEach(() => {
    URL.createObjectURL = original.create
    URL.revokeObjectURL = original.revoke
    jest.useRealTimers()
    jest.restoreAllMocks()
  })

  describe('openInNewTab', () => {
    it('opens the tab page of the preview, noopener, and never makes a blob of the file', () => {
      const create = jest.fn()
      URL.createObjectURL = create
      const open = jest.spyOn(window, 'open').mockReturnValue(null)

      TestBed.inject(ExchangeHtmlPreviewService).openInNewTab('/preview/exchange-tab/case/c-1/report.html')

      expect(open).toHaveBeenCalledWith('/preview/exchange-tab/case/c-1/report.html', '_blank', 'noopener')
      expect(create).not.toHaveBeenCalled()
    })

    it('keeps the query of the tab URL, and normalizes what the browser would', () => {
      const open = jest.spyOn(window, 'open').mockReturnValue(null)
      TestBed.inject(ExchangeHtmlPreviewService).openInNewTab(
        `${window.location.origin}/preview/exchange-tab/namespace/n-1/a%20b.html?x=1`
      )
      expect(open).toHaveBeenCalledWith('/preview/exchange-tab/namespace/n-1/a%20b.html?x=1', '_blank', 'noopener')
    })

    it.each([
      ['another origin', 'https://other.example/preview/exchange-tab/case/c-1/a.html'],
      ['a protocol-relative URL', '//other.example/preview/exchange-tab/case/c-1/a.html'],
      ['the frame route, which refuses to be a page', '/preview/exchange/case/c-1/a.html'],
      ['another path of the app', '/api/agentos/api/cases'],
      ['a path that leaves the route', '/preview/exchange-tab/../../api/x'],
      ['a blob URL', 'blob:http://localhost/7b2c'],
      ['a data URL', 'data:text/html,<script>1</script>'],
      ['a javascript URL', 'javascript:alert(1)'],
    ])('refuses %s', (_label, url) => {
      const open = jest.spyOn(window, 'open').mockReturnValue(null)
      TestBed.inject(ExchangeHtmlPreviewService).openInNewTab(url)
      expect(open).not.toHaveBeenCalled()
    })
  })

  describe('openBlobInNewTab', () => {
    it('opens a PDF from its own object URL, noopener, and revokes that URL later', () => {
      jest.useFakeTimers()
      const create = jest.fn().mockReturnValue('blob:http://localhost/pdf')
      const revoke = jest.fn()
      URL.createObjectURL = create
      URL.revokeObjectURL = revoke
      const open = jest.spyOn(window, 'open').mockReturnValue(null)
      const pdf = new Blob(['%PDF'], { type: 'application/pdf' })

      TestBed.inject(ExchangeHtmlPreviewService).openBlobInNewTab(pdf)

      expect(create).toHaveBeenCalledWith(pdf)
      expect(open).toHaveBeenCalledWith('blob:http://localhost/pdf', '_blank', 'noopener')
      expect(revoke).not.toHaveBeenCalled()
      jest.advanceTimersByTime(HTML_PREVIEW_URL_TTL_MS)
      expect(revoke).toHaveBeenCalledWith('blob:http://localhost/pdf')
    })

    it.each(['text/html', 'image/svg+xml', 'application/octet-stream', ''])(
      'refuses a blob typed %j: it would run with the origin of the app',
      (type) => {
        const create = jest.fn()
        URL.createObjectURL = create
        URL.revokeObjectURL = jest.fn()
        const open = jest.spyOn(window, 'open').mockReturnValue(null)

        TestBed.inject(ExchangeHtmlPreviewService).openBlobInNewTab(new Blob(['<script>1</script>'], { type }))

        expect(create).not.toHaveBeenCalled()
        expect(open).not.toHaveBeenCalled()
      }
    )
  })
})
