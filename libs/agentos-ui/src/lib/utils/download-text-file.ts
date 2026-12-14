/**
 * Saves [content] as a file named [filename] through a temporary object URL, the same way the
 * agent config, prompt and integration exports do.
 */
export function downloadTextFile(content: string, filename: string, mimeType = 'application/yaml'): void {
  downloadBlob(new Blob([content], { type: mimeType }), filename)
}

/**
 * Saves [blob] as a file named [filename] through a temporary object URL.
 *
 * The anchor is attached to the document for the click, and the object URL is revoked on the
 * next tick: some browsers start the download asynchronously and fail or save an empty file when
 * the URL is revoked, or the anchor detached, before the download has begun.
 */
export function downloadBlob(blob: Blob, filename: string): void {
  const url = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = filename
  anchor.style.display = 'none'
  document.body.appendChild(anchor)
  anchor.click()
  anchor.remove()
  setTimeout(() => URL.revokeObjectURL(url), 0)
}
