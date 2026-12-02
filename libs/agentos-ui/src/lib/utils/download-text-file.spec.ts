import { fakeAsync, tick } from '@angular/core/testing'
import { downloadTextFile } from './download-text-file'

describe('downloadTextFile', () => {
  const OBJECT_URL = 'blob:http://localhost/fake-object-url'

  let createObjectURL: jest.Mock
  let revokeObjectURL: jest.Mock
  let anchor: HTMLAnchorElement | undefined
  let attachedWhenClicked: boolean
  let blobs: Blob[]

  beforeEach(() => {
    anchor = undefined
    attachedWhenClicked = false
    blobs = []
    // jsdom implements neither createObjectURL nor revokeObjectURL.
    createObjectURL = jest.fn((blob: Blob) => {
      blobs.push(blob)
      return OBJECT_URL
    })
    revokeObjectURL = jest.fn()
    Object.defineProperty(URL, 'createObjectURL', { configurable: true, writable: true, value: createObjectURL })
    Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: revokeObjectURL })
    jest.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      anchor = this
      attachedWhenClicked = document.body.contains(this)
    })
  })

  afterEach(() => {
    jest.restoreAllMocks()
  })

  it('turns the content into a blob of the given mime type, YAML by default', () => {
    downloadTextFile('name: deploy\n', 'deploy.yaml')

    expect(createObjectURL).toHaveBeenCalledTimes(1)
    expect(blobs[0].type).toBe('application/yaml')
    expect(blobs[0].size).toBe('name: deploy\n'.length)
  })

  it('uses the mime type it is given', () => {
    downloadTextFile('{}', 'data.json', 'application/json')

    expect(blobs[0].type).toBe('application/json')
  })

  it('clicks a download anchor pointing at the object URL, named after the file', () => {
    downloadTextFile('name: deploy\n', 'deploy.yaml')

    expect(anchor).toBeDefined()
    expect(anchor!.getAttribute('href')).toBe(OBJECT_URL)
    expect(anchor!.download).toBe('deploy.yaml')
  })

  it('has the anchor attached to the document while clicking, then removes it', () => {
    downloadTextFile('name: deploy\n', 'deploy.yaml')

    expect(attachedWhenClicked).toBe(true)
    expect(document.body.contains(anchor!)).toBe(false)
  })

  it('revokes the object URL on the next tick, not before the download can start', fakeAsync(() => {
    downloadTextFile('name: deploy\n', 'deploy.yaml')

    expect(revokeObjectURL).not.toHaveBeenCalled()

    tick(0)

    expect(revokeObjectURL).toHaveBeenCalledTimes(1)
    expect(revokeObjectURL).toHaveBeenCalledWith(OBJECT_URL)
  }))
})
