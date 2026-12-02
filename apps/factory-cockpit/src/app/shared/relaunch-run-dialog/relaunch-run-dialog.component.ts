import { ChangeDetectionStrategy, Component, DestroyRef, inject, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms'
import { MatButtonModule } from '@angular/material/button'
import { MAT_DIALOG_DATA, MatDialogModule, MatDialogRef } from '@angular/material/dialog'
import { MatFormFieldModule } from '@angular/material/form-field'
import { MatIconModule } from '@angular/material/icon'
import { MatInputModule } from '@angular/material/input'
import { FactoryApiError, generateCorrelationId } from '../../core/factory-api.service'
import { FactoryStore } from '../../core/factory.store'
import { FactoryRun } from '../../core/models'

export interface RelaunchRunDialogData { run: FactoryRun }
export interface RelaunchRunDialogResult { workflowId: string; namespaceId: string }

@Component({
  selector: 'sf-relaunch-run-dialog',
  imports: [ReactiveFormsModule, MatButtonModule, MatDialogModule, MatFormFieldModule, MatInputModule, MatIconModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <h2 mat-dialog-title>Relaunch run</h2>
    <mat-dialog-content>
      <div data-relaunch-context>
        <p>{{ data.run.workflowType }} @if (data.run.definitionVersion) { v{{ data.run.definitionVersion }} }</p>
        @if (data.run.ticket) { <p>Ticket: {{ data.run.ticket }}</p> }
        <p>A new independent run will be started. This run is not modified.</p>
      </div>
      <form [formGroup]="form" (ngSubmit)="submit()" id="relaunch-form">
        <mat-form-field><mat-label>Title (optional)</mat-label><input matInput formControlName="title" data-relaunch-title />
          <mat-hint align="end">{{ form.controls.title.value.length }}/200</mat-hint>
          <mat-error>Title must not exceed 200 characters.</mat-error></mat-form-field>
        <mat-form-field><mat-label>Details / Instructions (optional)</mat-label><textarea matInput formControlName="initialRequest" data-relaunch-instructions></textarea>
          <mat-hint align="end">{{ form.controls.initialRequest.value.length }}/4000</mat-hint>
          <mat-error>Instructions must not exceed 4000 characters.</mat-error></mat-form-field>
      </form>
      @if (error(); as message) { <p role="alert" data-relaunch-error>{{ message }}</p> }
    </mat-dialog-content>
    <mat-dialog-actions align="end">
      <button mat-button [mat-dialog-close]="undefined" [disabled]="busy()">Cancel</button>
      <button mat-stroked-button type="submit" form="relaunch-form" [disabled]="busy() || form.invalid" data-relaunch-submit><mat-icon>replay</mat-icon>Relaunch</button>
    </mat-dialog-actions>
  `,
  styles: `mat-form-field { display: block; width: 100%; }`,
})
export class RelaunchRunDialogComponent {
  protected readonly data = inject<RelaunchRunDialogData>(MAT_DIALOG_DATA)
  private readonly ref = inject(MatDialogRef<RelaunchRunDialogComponent, RelaunchRunDialogResult>)
  private readonly store = inject(FactoryStore)
  private readonly destroyRef = inject(DestroyRef)
  protected readonly busy = signal(false)
  protected readonly error = signal<string | null>(null)
  private readonly initialTitle = this.data.run.title
  private readonly initialInstructions = this.data.run.initialRequest ?? ''
  protected readonly form = new FormGroup({
    title: new FormControl<string>(this.initialTitle, { nonNullable: true, validators: [Validators.maxLength(200)] }),
    initialRequest: new FormControl<string>(this.initialInstructions, { nonNullable: true, validators: [Validators.maxLength(4000)] }),
  })
  private previous?: { fingerprint: string; key: string }

  protected submit(): void {
    if (this.busy() || this.form.invalid) return
    const title = this.form.controls.title.value.trim()
    const initialRequest = this.form.controls.initialRequest.value.trim()
    const payload = {
      ...(title !== this.initialTitle.trim() ? { title } : {}),
      ...(initialRequest !== this.initialInstructions.trim() ? { initialRequest } : {}),
    }
    const fingerprint = JSON.stringify(payload)
    const key = this.previous?.fingerprint === fingerprint ? this.previous.key : generateCorrelationId()
    this.previous = { fingerprint, key }
    this.busy.set(true)
    this.error.set(null)
    this.ref.disableClose = true
    this.store.relaunchRun(this.data.run.id, payload, key, this.data.run.namespaceId).pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: (response) => this.ref.close({ workflowId: response.workflowId, namespaceId: response.namespaceId }),
      error: (error: FactoryApiError) => { this.busy.set(false); this.ref.disableClose = false; this.error.set(error.message) },
    })
  }
}
