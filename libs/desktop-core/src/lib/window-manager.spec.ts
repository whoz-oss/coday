import { mainWindowChrome, TRAFFIC_LIGHT_POSITION } from './window-manager'

describe('mainWindowChrome', () => {
  it('hides the title bar and places the traffic lights on macOS when frameless', () => {
    const chrome = mainWindowChrome('darwin', true)
    expect(chrome.windowOptions.titleBarStyle).toBe('hidden')
    expect(chrome.windowOptions.trafficLightPosition).toEqual(TRAFFIC_LIGHT_POSITION)
    expect(chrome.bodyClasses).toEqual(['desktop', 'desktop-frameless'])
  })

  it('keeps the native frame on macOS when not frameless', () => {
    const chrome = mainWindowChrome('darwin', false)
    expect(chrome.windowOptions).toEqual({})
    expect(chrome.bodyClasses).toEqual(['desktop'])
  })

  it.each(['win32', 'linux'] as const)('keeps the native frame on %s even when frameless is requested', (platform) => {
    const chrome = mainWindowChrome(platform, true)
    expect(chrome.windowOptions).toEqual({})
    expect(chrome.bodyClasses).toEqual(['desktop'])
  })
})
