# Design System Guidelines

## Purpose

`libs/design-system` is an **internal Angular library** (not publishable, no build target). It provides the reusable UI primitives of the app, with no business logic and no knowledge of any specific application. The page building blocks of the settings pages (`ds-page`, `ds-section-header`, `ds-form-field`, `ds-fieldset`, `ds-group`, `ds-form-actions`, `ds-card`, `ds-notice`, `ds-segmented`, `ds-disclosure`, `ds-member-row`, `ds-side-panel`, `ds-panel-section`, `dsButton`, `dsControl`, `dsCheck`, `dsDefinitionList`, `dsTable`, `ds-tag`, `ds-status`) live here, and `DS_PAGE_KIT` imports the common ones at once.

## Component Conventions

- Selector prefix: `ds-` (enforced by ESLint and `project.json` `"prefix": "ds"`); attribute directives are `dsXxx`.
- `standalone: true`, modern Angular syntax (`@if`, `@for`, `inject()`, signal `input()` / `output()`)
- Public API via inputs / outputs — keep it explicit and self-documenting
- No app-level service injection (no `Router`, no state services)
- `ViewEncapsulation.Emulated` (default) — never `None`

## Two kinds of primitive

- **A component with its own markup** (`ds-page`, `ds-form-field`, `ds-card`…): its stylesheet is in the component, so it is encapsulated and ships once.
- **A directive on a native element** (`dsButton`, `dsControl`, `dsTable`…): the element belongs to the consumer's template, so a component stylesheet cannot reach it (and `::ng-deep` is not allowed). Its look is a plain class (`.ds-button`, `.ds-control`, `.ds-table`…) in `src/styles/_primitives.scss`, which **the host app includes once** in its global styles (`@use 'libs/design-system/src/styles/primitives'`). It is not forwarded by the `styles` barrel, so a component never ships a copy.

## Type scale

`src/styles/_scale.scss` is the only place a font size is decided: title 25px, section heading 15px, body 14px, small 13px, micro 11px. Two families, both tokens of the skin: `--font-body` for text, `--font-heading` for buttons and micro labels, `--font-code` for code.

## CSS Token Contract

Components **consume** CSS custom properties via `var(--token)` for colours (never a colour fallback, rule `design-tokens/no-color-fallback`); a non-colour fallback such as `var(--radius-md, 0)` is allowed. They **never define** tokens — that is the host application's responsibility.

Rule: if a value appears in two or more places, use a `var()` reference. Never hardcode a colour or shadow that has a token equivalent.

Token definitions for the Coday app live in `apps/client/src/app/styles/colors.scss`. The full token list expected by both `design-system` and `agentos-ui` is documented in `libs/agentos-ui/src/styles/_contract.scss`.

## Theme

One service, one table: `DsThemeService` (`src/lib/theme/theme.service.ts`) owns the skin (`THEME_VARIANT_DEFINITIONS`: order, labels, modes, default `DEFAULT_THEME_VARIANT`) and the mode (light / dark / system) for the Coday client, the AgentOS UI and the Factory cockpit. It is the only writer of `<html data-theme>` and stores the choice under `agentos.theme.variant` / `agentos.theme.mode`. It has no dependency on the AgentOS barrel or API client, which is why it lives here; agentos-ui reads it through its `THEME_PORT`. The skin tokens are declared on the root element (`:root` / `:root[data-theme]`) and inherited by every element: the scope contract is in `libs/agentos-ui/src/styles/_contract.scss` ("Theme variants"). To add a skin, see "Adding a theme" in `libs/agentos-ui/GUIDELINES.md`.

## Angular Material adapter

One partial, `src/styles/_material-adapter.scss`, is the only place where Angular Material meets the design system: it maps the Material M3 system roles (`mat.theme` second argument: primary, surfaces, text, outline, error, inverse) and the component tokens (`mat.<component>-overrides`, snack bar and strong focus indicators included) onto the contract tokens of `libs/agentos-ui/src/styles/_contract.scss`, with the skin fonts for typography and `--color-focus-ring` for the visible keyboard focus. The Coday client and the Factory cockpit each include it **once, inside `html`** of their global stylesheet (`@include ds-material.adapter($density: 0)`, cockpit `-1`): the skin tokens are declared on the root, so the Material tokens resolve with the active skin and mode everywhere, CDK overlays under `<body>` and pages outside `agentos-shell` included. It is not forwarded by the styles barrel (it loads `@angular/material`).

- No `mat.theme` / `mat.*-overrides` anywhere else. A local deviation is a `--mat-*` token set on the host of the component that needs it (as `ds-icon-button` does) or a business variant of the app (the cockpit `sf-*` buttons).
- Limit: the `ds-*` components own their look and win over the adapter with their own host-level `--mat-*`; the adapter only gives the defaults of raw Material components. No colour literal or colour fallback in the adapter.
- Angular Material 22 reads only `--mat-*` names: a `--mdc-*` token has no reader and is reported by `design-tokens/no-undefined-token`.
- Removal: delete the `@include` line of each app and the partial. No token source and no business rule lives in it.

## Icons

One icon font: Material Symbols Outlined (class `material-symbols-outlined`), loaded by the `index.html` of each app with the same `css2` URL and `display=block` (a ligature name is never painted as text while the font loads). Never load or reference the classic icon fonts of Google: `tools/design-tokens/src/icon-font.spec.ts` fails on it.

- `mat-icon`: `provideDsIcons()` (`src/lib/icons/icons.ts`) sets the registry default font set; add it to the `app.config.ts` of each app. A `<mat-icon>` never takes a `fontSet` of its own.
- Axes: `src/styles/_icons.scss` (outlined, weight 400, grade 0, optical size 20) is plain CSS, included **once at the top level** of each app's global stylesheet (not forwarded by the barrel).
- Filled: `ds-icon--filled` (FILL 1) only where the filled glyph carries a state, such as a favourite (`ds-icon-button` `iconFilled`, `KebabMenuItem.iconFilled`). The glyph name stays the same in both states (`star`).
- A new ligature name is checked against the Material Symbols Outlined codepoints file: a name absent from it (an old `*_outline` name) is painted as text.

## Statuses and tags

Two primitives, two meanings:

- `ds-status` says **in which state** a thing is (`<ds-status tone="running" icon="progress_activity" spin>Running</ds-status>`). It takes a tone, never a business value. Tones: `running`, `waiting`, `blocked`, `failed`, `success`, `paused` (tokens `--status-<tone>-color` for the border and the 12 % tint, `--status-<tone>-text` for the text) and `neutral` (nothing to report: idle, killed, pending, destroyed; `--color-neutral-500` / `--color-text-secondary`). Sizes `md` (26px) and `sm` (24px).
- `ds-tag` says **what kind** of thing it is: a scope, a source, a category. Variants `accent`, `neutral`, `outline`, `warning`.
- The label (the projected text) is mandatory: a status is never shown by colour alone. The icon is optional and decorative (`aria-hidden`); `spin` is for an activity in progress only.
- The mapping from business statuses to tones is a typed table in the consumer (`Record<BusinessStatus, DsStatusTone>`), next to the page or the utils that own the status, with a spec that checks every value. Never put a business status in the design system.
- The contrast of the seven tones (text on the page and on its tint, six skin x mode) is checked by `tools/design-tokens/src/skin-tokens.spec.ts`; a tone that fails is a token question for the designer, not a local override.

## Adding a New Component

1. Create `src/lib/components/<name>/<name>.component.ts|scss` (a template file only when the markup is long)
2. Export from `src/index.ts`; add it to `DS_PAGE_KIT` if every page uses it
3. Use only tokens from the contract (`var(--token)` for colours, no colour fallback; a non-colour fallback is allowed), and sizes from the scale
4. Keep the component focused — no business logic, no state management
