import { Injectable } from '@angular/core'
import { OverlayContainer } from '@angular/cdk/overlay'

/** The element that carries the shared primitives of agentos-ui (.btn, .input, .tag...; see index.html and styles.scss). */
const SHELL_SELECTOR = 'agentos-shell'

/**
 * Puts the CDK overlay container inside `<agentos-shell>`.
 *
 * By default the CDK appends `.cdk-overlay-container` to `<body>`, so everything it renders (MatDialog, mat-select and
 * mat-autocomplete panels, mat-menu, tooltips, snack bars) lives OUTSIDE `agentos-shell`. The design tokens
 * (`--color-*`, `--radius-*`, `--font-*`, the whole skin selected by `<html data-theme>`) come from the root and reach
 * every element. The Material theme and its overrides come from the shared adapter, also emitted on the root
 * (libs/design-system/src/styles/_material-adapter.scss), so overlays under `<body>` already resolve them. What is still
 * emitted on `agentos-shell` is the shared primitives (`.btn`, `.input`, `.tag`...): hosting the container in the shell
 * makes the overlays inherit them, for the three skins, in light and dark, without copying a single value.
 *
 * Without an `agentos-shell` in the document (unit tests, another host page), it falls back to `<body>`, like the CDK.
 */
@Injectable()
export class ShellOverlayContainer extends OverlayContainer {
  protected override _createContainer(): void {
    super._createContainer()
    const shell = this._document.querySelector(SHELL_SELECTOR)
    // `super` created the container and appended it to <body>: move it, it is the same element (class, platform marker).
    if (shell && this._containerElement) shell.appendChild(this._containerElement)
  }
}
