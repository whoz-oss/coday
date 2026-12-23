export type DsDialogSize = 'sm' | 'md' | 'lg'

/**
 * The one table of dialog widths, shared by both engines: `ds-dialog` (in place) and MatDialog (`dsDialogSize`).
 *
 * `sm` = confirmations, `md` = choices and short forms, `lg` = reading content (a message, a diagnostic).
 * The full-size viewers (exchange diff, HTML full view, image lightbox) keep their own geometry.
 */
export const DS_DIALOG_WIDTHS: Readonly<Record<DsDialogSize, string>> = {
  sm: '28rem',
  md: '32rem',
  lg: '47.5rem',
}

/** Size options for MatDialog.open: same widths as ds-dialog, never wider or taller than the viewport. */
export function dsDialogSize(size: DsDialogSize): { width: string; maxWidth: string; maxHeight: string } {
  return { width: DS_DIALOG_WIDTHS[size], maxWidth: 'calc(100vw - 2rem)', maxHeight: 'calc(100dvh - 2rem)' }
}
