import * as fs from 'fs'
import * as path from 'path'

const PNG_SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])
const BRAND_NAVY = '#182958'
const BRAND_CYAN = '#49d6ea'

interface ManifestIcon {
  src: string
  sizes: string
  type: string
  purpose: string
}

const publicDir = path.resolve(__dirname, '../public')
const manifest = JSON.parse(fs.readFileSync(path.join(publicDir, 'manifest.json'), 'utf8')) as {
  id: string
  scope: string
  start_url: string
  theme_color: string
  background_color: string
  icons: ManifestIcon[]
}
const indexHtml = fs.readFileSync(path.resolve(__dirname, 'index.html'), 'utf8')

function readPng(file: string): { width: number; height: number } {
  const bytes = fs.readFileSync(file)
  expect(bytes.subarray(0, 8).equals(PNG_SIGNATURE)).toBe(true)
  return { width: bytes.readUInt32BE(16), height: bytes.readUInt32BE(20) }
}

describe('PWA manifest and icons', () => {
  it('has a stable identity and scope', () => {
    expect(manifest.id).toBe('/')
    expect(manifest.scope).toBe('/')
    expect(manifest.start_url).toBe('/')
  })

  it('declares any and maskable icons as separate entries', () => {
    const declared = manifest.icons.map((icon) => `${icon.sizes} ${icon.purpose}`).sort()
    expect(declared).toEqual(['192x192 any', '512x512 any', '512x512 maskable'])
    manifest.icons.forEach((icon) => expect(icon.purpose).not.toContain(' '))
  })

  it('ships every manifest icon as a PNG of the declared size', () => {
    manifest.icons.forEach((icon) => {
      const file = path.join(publicDir, icon.src)
      expect(fs.existsSync(file)).toBe(true)
      const { width, height } = readPng(file)
      expect(`${width}x${height}`).toBe(icon.sizes)
    })
  })

  it('ships a 180x180 apple touch icon referenced by index.html', () => {
    expect(readPng(path.join(publicDir, 'apple-touch-icon.png'))).toEqual({ width: 180, height: 180 })
    expect(indexHtml).toMatch(/rel="apple-touch-icon"\s+href="\/apple-touch-icon\.png"/)
  })

  it('uses the brand navy in the manifest and the theme-color meta', () => {
    expect(manifest.theme_color).toBe(BRAND_NAVY)
    expect(manifest.background_color).toBe(BRAND_NAVY)
    const meta = /<meta\s+name="theme-color"\s+content="([^"]+)"/.exec(indexHtml)
    expect(meta?.[1]).toBe(BRAND_NAVY)
  })

  it('declares the brand colours as tokens', () => {
    const colors = fs.readFileSync(path.resolve(__dirname, 'app/styles/colors.scss'), 'utf8')
    expect(colors).toMatch(new RegExp(`--color-brand-navy:\\s*${BRAND_NAVY};`))
    expect(colors).toMatch(new RegExp(`--color-brand-cyan:\\s*${BRAND_CYAN};`))
  })

  it('versions the vector sources with the brand navy background', () => {
    ;['icon.svg', 'icon-maskable.svg'].forEach((name) => {
      const svg = fs.readFileSync(path.resolve(__dirname, '../branding', name), 'utf8')
      const rect = /<rect\b[^>]*\bfill="([^"]+)"/.exec(svg)
      expect(rect?.[1]).toBe(BRAND_NAVY)
    })
  })
})
