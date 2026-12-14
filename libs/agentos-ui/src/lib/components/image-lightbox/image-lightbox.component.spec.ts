import { ApplicationRef, ComponentRef, createComponent, EnvironmentInjector } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ImageLightboxComponent } from './image-lightbox.component'

describe('ImageLightboxComponent', () => {
  afterEach(() => TestBed.resetTestingModule())

  function make(): ComponentRef<ImageLightboxComponent> {
    const ref = createComponent(ImageLightboxComponent, { environmentInjector: TestBed.inject(EnvironmentInjector) })
    TestBed.inject(ApplicationRef).attachView(ref.hostView)
    ref.setInput('src', 'blob:full')
    ref.setInput('name', 'shot.png')
    ref.changeDetectorRef.detectChanges()
    return ref
  }

  const host = (ref: ComponentRef<ImageLightboxComponent>) => ref.location.nativeElement as HTMLElement

  it('shows the image with its name as alternative text', () => {
    const img = host(make()).querySelector<HTMLImageElement>('.image-lightbox__full')!

    expect(img.getAttribute('src')).toBe('blob:full')
    expect(img.alt).toBe('shot.png')
  })

  it('is an open dialog named after the image', () => {
    const dialog = host(make()).querySelector<HTMLDialogElement>('dialog.image-lightbox')!

    expect(dialog.hasAttribute('open')).toBe(true)
    expect(dialog.getAttribute('aria-label')).toBe('shot.png')
  })

  it('emits closed once on the close button', () => {
    const ref = make()
    const closed = jest.fn()
    ref.instance.closed.subscribe(closed)

    host(ref).querySelector<HTMLButtonElement>('.image-lightbox__close button')!.click()

    expect(closed).toHaveBeenCalledTimes(1)
  })

  it('emits closed once on the backdrop', () => {
    const ref = make()
    const closed = jest.fn()
    ref.instance.closed.subscribe(closed)

    host(ref).querySelector<HTMLButtonElement>('.image-lightbox__backdrop')!.click()

    expect(closed).toHaveBeenCalledTimes(1)
  })

  it('emits closed once on Escape', () => {
    const ref = make()
    const closed = jest.fn()
    ref.instance.closed.subscribe(closed)

    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))

    expect(closed).toHaveBeenCalledTimes(1)
  })

  it('prevents the native cancel of the dialog, the host closes it', () => {
    const ref = make()
    const event = new Event('cancel', { cancelable: true })

    host(ref).querySelector('dialog')!.dispatchEvent(event)

    expect(event.defaultPrevented).toBe(true)
  })
})
