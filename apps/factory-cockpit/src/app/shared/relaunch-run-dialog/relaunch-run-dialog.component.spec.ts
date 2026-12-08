import { TestBed } from '@angular/core/testing'
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog'
import { Subject, of } from 'rxjs'
import { FactoryStore } from '../../core/factory.store'
import { RelaunchRunDialogComponent } from './relaunch-run-dialog.component'

describe('RelaunchRunDialogComponent', () => {
  it('disables submission while loading and shows a load error', async () => {
    const loading = new Subject<never>()
    const store = { loadRelaunchContext: jest.fn().mockReturnValue(loading), relaunchRun: jest.fn() }
    await TestBed.configureTestingModule({
      imports: [RelaunchRunDialogComponent],
      providers: [
        { provide: FactoryStore, useValue: store },
        { provide: MAT_DIALOG_DATA, useValue: { workflowId: 'source', namespaceId: 'ns' } },
        { provide: MatDialogRef, useValue: { close: jest.fn(), disableClose: false } },
      ],
    }).compileComponents()
    const fixture = TestBed.createComponent(RelaunchRunDialogComponent)
    fixture.detectChanges()
    const host = fixture.nativeElement as HTMLElement
    expect(host.querySelector('mat-spinner')).not.toBeNull()
    expect(host.querySelector<HTMLButtonElement>('[data-relaunch-submit]')?.disabled).toBe(true)
    loading.error({ message: 'Cannot load source' })
    fixture.detectChanges()
    expect(host.querySelector('[data-relaunch-error]')?.textContent).toContain('Cannot load source')
    expect(host.querySelector<HTMLButtonElement>('[data-relaunch-submit]')?.disabled).toBe(true)
  })

  it('submits unchanged values as inheritance and closes with the new identity', async () => {
    const store = {
      loadRelaunchContext: jest.fn().mockReturnValue(
        of({
          workflowId: 'source',
          namespaceId: 'ns',
          title: 'Original',
          workflowType: 'delivery',
          ticket: 'WZ-1',
          initialRequest: 'Details',
        })
      ),
      relaunchRun: jest.fn().mockReturnValue(of({ workflowId: 'new', namespaceId: 'ns' })),
    }
    const ref = { close: jest.fn(), disableClose: false }
    await TestBed.configureTestingModule({
      imports: [RelaunchRunDialogComponent],
      providers: [
        { provide: FactoryStore, useValue: store },
        { provide: MAT_DIALOG_DATA, useValue: { workflowId: 'source', namespaceId: 'ns' } },
        { provide: MatDialogRef, useValue: ref },
      ],
    }).compileComponents()
    const fixture = TestBed.createComponent(RelaunchRunDialogComponent)
    fixture.detectChanges()
    const host = fixture.nativeElement as HTMLElement
    expect(host.querySelector('[data-relaunch-context]')?.textContent).toContain('WZ-1')
    expect(host.querySelector<HTMLTextAreaElement>('[data-relaunch-instructions]')?.value).toBe('Details')
    host.querySelector<HTMLFormElement>('form')!.dispatchEvent(new Event('submit'))
    expect(store.relaunchRun).toHaveBeenCalledWith('source', {}, expect.any(String), 'ns')
    expect(ref.close).toHaveBeenCalledWith({ workflowId: 'new', namespaceId: 'ns' })
  })

  it('retains edits and reuses the key for an identical retry', async () => {
    const request = new Subject<never>()
    const store = {
      loadRelaunchContext: jest.fn().mockReturnValue(
        of({
          workflowId: 'source',
          namespaceId: 'ns',
          title: 'Original',
          workflowType: 'delivery',
          definitionVersion: '1.0.0',
          initialRequest: 'Details',
        })
      ),
      relaunchRun: jest.fn().mockReturnValue(request),
    }
    const ref = { close: jest.fn(), disableClose: false }
    await TestBed.configureTestingModule({
      imports: [RelaunchRunDialogComponent],
      providers: [
        { provide: FactoryStore, useValue: store },
        { provide: MAT_DIALOG_DATA, useValue: { workflowId: 'source', namespaceId: 'ns' } },
        { provide: MatDialogRef, useValue: ref },
      ],
    }).compileComponents()
    const fixture = TestBed.createComponent(RelaunchRunDialogComponent)
    fixture.detectChanges()
    const host = fixture.nativeElement as HTMLElement
    expect(host.querySelector('[data-relaunch-context]')?.textContent).toContain('delivery')
    const title = host.querySelector<HTMLInputElement>('[data-relaunch-title]')!
    expect(title.value).toBe('Original')
    title.value = 'Edited'
    title.dispatchEvent(new Event('input'))
    host.querySelector<HTMLFormElement>('form')!.dispatchEvent(new Event('submit'))
    host.querySelector<HTMLFormElement>('form')!.dispatchEvent(new Event('submit'))
    expect(store.relaunchRun).toHaveBeenCalledTimes(1)
    const key = store.relaunchRun.mock.calls[0][2]
    request.error({ code: 'RELAUNCH_INPUTS_INCOMPATIBLE', message: 'Incompatible inputs' })
    fixture.detectChanges()
    expect(host.querySelector('[data-relaunch-error]')?.textContent).toContain('Incompatible inputs')
    expect(title.value).toBe('Edited')
    expect(ref.disableClose).toBe(false)
    store.relaunchRun.mockReturnValue(new Subject())
    host.querySelector<HTMLFormElement>('form')!.dispatchEvent(new Event('submit'))
    expect(store.relaunchRun.mock.calls[1][2]).toBe(key)
    expect(store.relaunchRun.mock.calls[1][1]).toEqual({ title: 'Edited' })
    const secondRequest = store.relaunchRun.mock.results[1]!.value as Subject<never>
    secondRequest.error({ message: 'Retry failed' })
    fixture.detectChanges()
    const instructions = host.querySelector<HTMLTextAreaElement>('[data-relaunch-instructions]')!
    instructions.value = ''
    instructions.dispatchEvent(new Event('input'))
    store.relaunchRun.mockReturnValue(new Subject())
    host.querySelector<HTMLFormElement>('form')!.dispatchEvent(new Event('submit'))
    expect(store.relaunchRun.mock.calls[2][2]).not.toBe(key)
    expect(store.relaunchRun.mock.calls[2][1]).toEqual({ title: 'Edited', initialRequest: '' })
  })
})
