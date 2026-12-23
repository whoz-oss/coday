import { ChangeDetectionStrategy, Component, DestroyRef, inject, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms'
import { MAT_DIALOG_DATA, MatDialogModule, MatDialogRef } from '@angular/material/dialog'
import { MatFormFieldModule } from '@angular/material/form-field'
import { MatIconModule } from '@angular/material/icon'
import { MatInputModule } from '@angular/material/input'
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner'
import { ButtonDirective } from '@whoz-oss/design-system'
import { FactoryApiError, generateCorrelationId } from '../../core/factory-api.service'
import { FactoryStore } from '../../core/factory.store'
import { RelaunchContext } from '../../core/mappers'

export interface RelaunchRunDialogData {
  workflowId: string
  namespaceId?: string
}
export interface RelaunchRunDialogResult {
  workflowId: string
  namespaceId: string
}

/** Material dialog; sizes `dsDialogSize`, actions per the Dialogs contract. */
@Component({
  selector: 'sf-relaunch-run-dialog',
  imports: [
    ReactiveFormsModule,
    ButtonDirective,
    MatDialogModule,
    MatFormFieldModule,
    MatInputModule,
    MatIconModule,
    MatProgressSpinnerModule,
  ],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <h2 mat-dialog-title>Relaunch run</h2>
    <mat-dialog-content>
      @if (loading()) {
        <mat-spinner diameter="32" aria-label="Loading run context" />
      }
      @if (context(); as source) {
        <div data-relaunch-context>
          <p>
            {{ source.workflowType }}
            @if (source.definitionVersion) {
              v{{ source.definitionVersion }}
            }
          </p>
          @if (source.ticket) {
            <p>Ticket: {{ source.ticket }}</p>
          }
          <p>A new independent run will be started. This run is not modified.</p>
        </div>
      }
      <form [formGroup]="form" (ngSubmit)="submit()" id="relaunch-form">
        <mat-form-field>
          <mat-label>Title (optional)</mat-label>
          <input matInput formControlName="title" data-relaunch-title />
          <mat-hint align="end">{{ form.controls.title.value.length }}/200</mat-hint>
          <mat-error>Title must not exceed 200 characters.</mat-error>
        </mat-form-field>
        <mat-form-field>
          <mat-label>Details / Instructions (optional)</mat-label>
          <textarea matInput formControlName="initialRequest" data-relaunch-instructions></textarea>
          <mat-hint align="end">{{ form.controls.initialRequest.value.length }}/4000</mat-hint>
          <mat-error>Instructions must not exceed 4000 characters.</mat-error>
        </mat-form-field>
      </form>
      @if (error(); as message) {
        <p role="alert" data-relaunch-error>{{ message }}</p>
      }
    </mat-dialog-content>
    <mat-dialog-actions align="end">
      <button dsButton [mat-dialog-close]="undefined" [disabled]="busy()">Close</button>
      <button
        dsButton
        variant="primary"
        type="submit"
        form="relaunch-form"
        [disabled]="busy() || loading() || !context() || form.invalid"
        data-relaunch-submit
      >
        <mat-icon>replay</mat-icon>Relaunch
      </button>
    </mat-dialog-actions>
  `,
  styles: `
    mat-form-field {
      display: block;
      width: 100%;
    }
  `,
})
export class RelaunchRunDialogComponent {
  private readonly data = inject<RelaunchRunDialogData>(MAT_DIALOG_DATA)
  private readonly ref = inject(MatDialogRef<RelaunchRunDialogComponent, RelaunchRunDialogResult>)
  private readonly store = inject(FactoryStore)
  private readonly destroyRef = inject(DestroyRef)
  protected readonly loading = signal(true)
  protected readonly context = signal<RelaunchContext | null>(null)
  protected readonly busy = signal(false)
  protected readonly error = signal<string | null>(null)
  protected readonly form = new FormGroup({
    title: new FormControl<string>('', { nonNullable: true, validators: [Validators.maxLength(200)] }),
    initialRequest: new FormControl<string>('', { nonNullable: true, validators: [Validators.maxLength(4000)] }),
  })
  private previous?: { fingerprint: string; key: string }

  constructor() {
    this.form.disable()
    this.store
      .loadRelaunchContext(this.data.workflowId, this.data.namespaceId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (context) => {
          this.context.set(context)
          this.form.setValue({ title: context.title, initialRequest: context.initialRequest ?? '' })
          this.form.enable()
          this.loading.set(false)
        },
        error: (error: FactoryApiError) => {
          this.loading.set(false)
          this.error.set(error.message)
        },
      })
  }

  protected submit(): void {
    const context = this.context()
    if (this.busy() || this.loading() || !context || this.form.invalid) return
    const title = this.form.controls.title.value.trim()
    const initialRequest = this.form.controls.initialRequest.value.trim()
    const payload = {
      ...(title !== context.title.trim() ? { title } : {}),
      ...(initialRequest !== (context.initialRequest ?? '').trim() ? { initialRequest } : {}),
    }
    const fingerprint = JSON.stringify(payload)
    const key = this.previous?.fingerprint === fingerprint ? this.previous.key : generateCorrelationId()
    this.previous = { fingerprint, key }
    this.busy.set(true)
    this.error.set(null)
    this.ref.disableClose = true
    this.store
      .relaunchRun(this.data.workflowId, payload, key, this.data.namespaceId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (response) => this.ref.close({ workflowId: response.workflowId, namespaceId: response.namespaceId }),
        error: (error: FactoryApiError) => {
          this.busy.set(false)
          this.ref.disableClose = false
          this.error.set(error.message)
        },
      })
  }
}
