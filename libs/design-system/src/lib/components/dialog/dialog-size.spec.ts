import { DS_DIALOG_WIDTHS, dsDialogSize } from './dialog-size'

describe('dsDialogSize', () => {
  it('has one width per size', () => {
    expect(DS_DIALOG_WIDTHS).toEqual({ sm: '28rem', md: '32rem', lg: '47.5rem' })
  })

  it.each([
    ['sm', '28rem'],
    ['md', '32rem'],
    ['lg', '47.5rem'],
  ] as const)('gives the %s width to MatDialog', (size, width) => {
    expect(dsDialogSize(size).width).toBe(width)
  })

  it('never exceeds the viewport', () => {
    const options = dsDialogSize('lg')
    expect(options.maxWidth).toBe('calc(100vw - 2rem)')
    expect(options.maxHeight).toBe('calc(100dvh - 2rem)')
  })
})
