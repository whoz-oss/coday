import { Injectable } from '@angular/core'
import { OverlayContainer } from '@angular/cdk/overlay'

/** The element that carries the Material theme, its overrides and the shared primitives (see index.html and styles.scss). */
const SHELL_SELECTOR = 'agentos-shell'

/**
 * Puts the CDK overlay container inside `<agentos-shell>`.
 *
 * By default the CDK appends `.cdk-overlay-container` to `<body>`, so everything it renders (MatDialog, mat-select and
 * mat-autocomplete panels, mat-menu, tooltips, snack bars) lives OUTSIDE `agentos-shell`. The design tokens
 * (`--color-*`, `--radius-*`, `--font-*`, the whole skin selected by `<html data-theme>`) come from the root and reach
 * every element, but the Material theme and its overrides (styles/_material.scss) and the shared primitives are emitted
 * on `agentos-shell`: an overlay under `<body>` would fall back to the Material defaults. Hosting the container in the
 * shell makes the overlays inherit them, for the three skins, in light and dark, without copying a single value.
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
