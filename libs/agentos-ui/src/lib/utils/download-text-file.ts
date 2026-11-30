/**
 * Saves [content] as a file named [filename] through a temporary object URL, the same way the
 * agent config, prompt and integration exports do.
 */
export function downloadTextFile(content: string, filename: string, mimeType = 'application/yaml'): void {
  const blob = new Blob([content], { type: mimeType })
  const url = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = filename
  anchor.click()
  URL.revokeObjectURL(url)
}
