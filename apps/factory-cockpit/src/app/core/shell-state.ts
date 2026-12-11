import { Injectable, signal } from '@angular/core'

export interface Crumb {
  label: string
  link?: string
  queryParams?: Record<string, string>
  mono?: boolean
}

/** Breadcrumb shown in the top bar; each page sets it. */
@Injectable({ providedIn: 'root' })
export class ShellState {
  readonly crumbs = signal<Crumb[]>([])
}
