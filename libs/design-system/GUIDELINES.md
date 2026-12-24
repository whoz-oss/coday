# Design System Guidelines

## Purpose

`libs/design-system` is an **internal Angular library** (not publishable, no build target). It provides the reusable UI primitives of the app, with no business logic and no knowledge of any specific application. The page building blocks of the settings pages (`ds-page`, `ds-section-header`, `ds-form-field`, `ds-search-field`, `ds-fieldset`, `ds-group`, `ds-form-actions`, `ds-card`, `ds-notice`, `ds-spinner`, `ds-empty-state`, `ds-segmented`, `ds-disclosure`, `ds-member-row`, `ds-side-panel`, `ds-panel-section`, `ds-drawer`, `dsSurface`, `dsButton`, `dsIconButton`, `dsControl`, `dsCheck`, `dsDefinitionList`, `dsMenu`, `dsMenuItem`, `dsMenuSeparator`, `ds-kebab-menu`, `ds-option-list`, `dsTable`, `ds-tag`, `ds-status`, `ds-dialog`, `ds-confirm-dialog`, `ds-autocomplete-input`, `ds-json-schema-form`, `ds-slider`) live here, and `DS_PAGE_KIT` imports the common ones at once.

## Component Conventions

- Selector prefix: `ds-` (enforced by ESLint and `project.json` `"prefix": "ds"`); attribute directives are `dsXxx`.
- `standalone: true`, modern Angular syntax (`@if`, `@for`, `inject()`, signal `input()` / `output()`)
- Public API via inputs / outputs — keep it explicit and self-documenting
- No app-level service injection (no `Router`, no state services)
- `ViewEncapsulation.Emulated` (default) — never `None`

## Two kinds of primitive

- **A component with its own markup** (`ds-page`, `ds-form-field`, `ds-card`…): its stylesheet is in the component, so it is encapsulated and ships once.
- **A directive on a native element** (`dsButton`, `dsIconButton`, `dsControl`, `dsTable`…): the element belongs to the consumer's template, so a component stylesheet cannot reach it (and `::ng-deep` is not allowed). Its look is a plain class (`.ds-button`, `.ds-control`, `.ds-table`…) in `src/styles/_primitives.scss`, which **the host app includes once** in its global styles (`@use 'libs/design-system/src/styles/primitives'`). It is not forwarded by the `styles` barrel, so a component never ships a copy.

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

- No `mat.theme` / `mat.*-overrides` anywhere else. A local deviation is a `--mat-*` token set on the host of the component that needs it (as `ds-icon-button` does) or a business variant of the app.
- Limit: the `ds-*` components own their look and win over the adapter with their own host-level `--mat-*`; the adapter only gives the defaults of raw Material components. No colour literal or colour fallback in the adapter.
- Angular Material 22 reads only `--mat-*` names: a `--mdc-*` token has no reader and is reported by `design-tokens/no-undefined-token`.
- Removal: delete the `@include` line of each app and the partial. No token source and no business rule lives in it.

## Icons

One icon font: Material Symbols Outlined (class `material-symbols-outlined`), loaded by the `index.html` of each app with the same `css2` URL and `display=block` (a ligature name is never painted as text while the font loads). Never load or reference the classic icon fonts of Google: `tools/design-tokens/src/icon-font.spec.ts` fails on it.

- `mat-icon`: `provideDsIcons()` (`src/lib/icons/icons.ts`) sets the registry default font set; add it to the `app.config.ts` of each app. A `<mat-icon>` never takes a `fontSet` of its own.
- Axes: `src/styles/_icons.scss` (outlined, weight 400, grade 0, optical size 20) is plain CSS, included **once at the top level** of each app's global stylesheet (not forwarded by the barrel).
- Filled: `ds-icon--filled` (FILL 1) only where the filled glyph carries a state, such as a favourite (`ds-icon-button` `iconFilled`, `KebabMenuItem.iconFilled`). The glyph name stays the same in both states (`star`).
- A new ligature name is checked against the Material Symbols Outlined codepoints file: a name absent from it (an old `*_outline` name) is painted as text.

## Buttons

Two roles, two reference implementations, both **directives on a native element** (so `type`, `disabled`, `click`, `routerLink`, `mat-dialog-close` and `matMenuTriggerFor` keep their native behaviour). Never a local button look (`.btn`, `__btn`, `__button`, a cockpit `sf-*` variant), never a `mat-*-button`: `tools/design-tokens/src/button-family.spec.ts` fails on it. Material still renders buttons internally (paginator, snack bar): the adapter keeps their defaults.

- **Text button, `dsButton`** on `<button>` / `<a>` (`button.directive.ts`). `variant`: `primary`, `secondary` (default), `danger` (outlined), `danger-solid` (filled confirm), `ghost` (text action), `ghost-danger` (text destructive). `size`: `md` (default), `lg`. `loading`: `aria-busy` + spinner (bind `[disabled]` too when the action must not be repeated). `type`: `button` (default), `submit`, `reset`, set on a `<button>` only.
- **Icon button, `dsIconButton`** on `<button>` / `<a>` (`icon-button.directive.ts`). `label` is **required** (`aria-label` + `title`). `variant`: `default`, `primary`, `danger`, `neutral`, `filled`, `outlined` (shell chrome). `size`: `sm` (32 px), `md` (40 px, default). `shape`: `square` (default), `round` (composer toolbar). `pressed`: `null` (not a toggle) or `true` / `false` for a toggle such as a favourite (`aria-pressed`). `type`: `button` or `submit`. The glyph is a child (`mat-icon`, `.material-symbols-outlined`, `svg`) with `aria-hidden="true"`. `<ds-icon-button>` is its thin component wrapper (`icon`, `title`, `variant`, `size`, `shape`, `pressed`, `(action)`).
- **Target sizes** (`strategy/ux.md`): an icon button is at least 32 × 32 px on desktop and 44 × 44 px with `(pointer: coarse)`; a text button is at least 32 px high on desktop and 44 px with a coarse pointer or below 760 px. There is no compact size. A layout that needs a bigger button sets `--ds-icon-button-size` / `--ds-icon-button-icon-size` (never a smaller one).
- **Focus and states**: `:focus-visible` draws `--color-focus-ring`; hover, pressed and disabled use `--color-state-hover`, `--color-state-pressed` and `--opacity-disabled`.
- **Components that add a responsibility keep it and delegate the look**: `ds-copy-button` (clipboard), `ds-kebab-menu` (menu, its trigger is a `dsIconButton`), `agentos-row-delete-action` (two-step confirmation, `dsButton`), `ds-icon-button` (component wrapper).

## Dialogs

One contract for every modal dialog, whatever the engine: a **title** (required, the accessible name), an optional **description** (the accessible description), **content** (the part that scrolls), **actions** (always visible), a **size**. A dialog is never drawn with a local backdrop or surface: `tools/design-tokens/src/dialog-family.spec.ts` fails on a hand-made `aria-modal`, on a local `--color-overlay` / `--color-modal-*` surface and on a Material dialog opened without `dsDialogSize`.

- **Sizes** (one table, `dialog-size.ts`): `sm` 28rem (confirmations), `md` 32rem (choices and short forms, default), `lg` 47.5rem (reading: a message, a diagnostic). Never wider or taller than the screen minus a margin: the content scrolls, the title and the actions stay.
- **Action roles**: the dismiss action is a `dsButton` (secondary), the main action `variant="primary"`, or `variant="danger-solid"` when it deletes, stops or discards something. At most one main action; dismiss first, then main. An action inside or bound to a `<form>` keeps an explicit `type`.
- **`ds-dialog`** (in place): open while rendered, there is no `open` input, the host wraps it in `@if (open())`. Inputs: `heading` (required), `description`, `ariaDescribedBy` (id of an element of the content, wins over `description`), `size`, `dialogRole` (`dialog` or `alertdialog`). Slots: the content, and `[dsDialogActions]` (project it with `<ng-container ngProjectAs="[dsDialogActions]">`). Output `dismissed`: Escape, or a click on the backdrop itself. The dialog never closes itself: the host decides, so a busy dialog refuses by ignoring `dismissed`, and an error stays in the dialog.
- **Focus**: the first element marked `data-ds-dialog-focus`, else the first focusable of the content, then of the actions, else the panel. Tab and Shift+Tab wrap inside; on close the focus goes back to the opener. A field that appears later (a preview that loads) is focused by the host.
- **`ds-confirm-dialog`** is `ds-dialog` (`sm`) with a Cancel and a Confirm. `destructive` makes Confirm `danger-solid` and puts the initial focus on Cancel, the least destructive action. It keeps `role="dialog"`.
- **Material dialogs** (the Factory cockpit, the AgentOS file viewers) keep Material as their engine: open them with `{ ...dsDialogSize('md'), data }`, write `mat-dialog-title`, `mat-dialog-content` (it scrolls, no local `max-height`) and `<mat-dialog-actions align="end">`. The adapter draws the surface, the title size and the backdrop.
- **Exempted**: the full-size viewers (exchange diff, HTML full view, image lightbox) keep their own geometry; the non-modal popovers, sheets and drawers that carry `role="dialog"` belong to other families.

## Statuses and tags

Two primitives, two meanings:

- `ds-status` says **in which state** a thing is (`<ds-status tone="running" icon="progress_activity" spin>Running</ds-status>`). It takes a tone, never a business value. Tones: `running`, `waiting`, `blocked`, `failed`, `success`, `paused` (tokens `--status-<tone>-color` for the border and the 12 % tint, `--status-<tone>-text` for the text) and `neutral` (nothing to report: idle, killed, pending, destroyed; `--color-neutral-500` / `--color-text-secondary`). Sizes `md` (26px) and `sm` (24px).
- `ds-tag` says **what kind** of thing it is: a scope, a source, a category. Variants `accent`, `neutral`, `outline`, `warning`.
- The label (the projected text) is mandatory: a status is never shown by colour alone. The icon is optional and decorative (`aria-hidden`); `spin` is for an activity in progress only.
- The mapping from business statuses to tones is a typed table in the consumer (`Record<BusinessStatus, DsStatusTone>`), next to the page or the utils that own the status, with a spec that checks every value. Never put a business status in the design system.
- The contrast of the seven tones (text on the page and on its tint, six skin x mode) is checked by `tools/design-tokens/src/skin-tokens.spec.ts`; a tone that fails is a token question for the designer, not a local override.

## Form fields

One field look, owned by the primitives; a page never draws a local one (`.field`, `__input`, `__label`, `context-field`…): `tools/design-tokens/src/field-family.spec.ts` fails on a native `<input>`, `<select>` or `<textarea>` that is not in the family, and on the removed local copies.

- **Which primitive**: text, number, select, textarea = the native element with `dsControl` inside `<ds-form-field>`; checkbox, radio, switch = the native input inside `<label dsCheck>`; a group of related controls = `<ds-fieldset>` (`variant="plain"` for a short group in a dialog or a small form) or a `ds-form-field` without `controlId`; a short exclusive choice = `ds-segmented`; ordered steps = `ds-slider`; search-as-you-type = `ds-autocomplete-input`; schema-driven = `ds-json-schema-form`. The native element keeps carrying the behaviour (`formControl`, `ngModel`, `[value]` / `(input)`, `name`, `required`).
- **Filter and search box**: `<ds-search-field>` around an `input dsControl type="search"` with an `aria-label` (the hidden label; the placeholder is never the name). The field draws the search icon; a clear button is marked `dsSearchFieldClear` and sits inside the box. The page owns the value, Escape and the clear behaviour. `ds-autocomplete-input` is for search-as-you-type with a suggestion list, `ds-search-field` for filtering what is on screen.
- **In-row editor** (rename, inline title, link): a `dsControl` named by its `aria-label` (or an existing `<label for>`), no compact size; `invalid` / `describedBy` carry the error wiring.
- **What the field wires** (`DS_FORM_FIELD`, read by `dsControl`): the label targets the control (`controlId` = the control `id`); `aria-describedby` lists the hint and the error currently shown (the field generates the ids, `hintId` / `errorId` are optional); `aria-invalid="true"` while an error is shown; `aria-required="true"` from `required`; the error is `role="alert"`. A label without `controlId` labels a group (`role="group"` + `aria-labelledby`).
- **Never write `aria-describedby` / `aria-invalid` on a control inside a field.** Outside a field, or for one row of a group, use the `dsControl` inputs `invalid` and `describedBy`.
- **States**: `required` (asterisk `aria-hidden`), `disabled` and `readonly` use the native attributes (`.ds-control:disabled`, `[readonly]`); `<ds-fieldset disabled>` disables everything inside. Focus is `--color-focus-ring` on every control, checkbox and radio.
- **Sizes**: 14 px text (mono included), at least 32 px high on desktop and 44 px with a coarse pointer or below 760 px, checkbox and radio rows included. There is no compact size: a denser field is a written exception of `strategy/ux.md`.
- **A class kept on a `dsControl` is a hook or a layout rule** (flex, margin, width, min-width, max-width, align-self, order, grid): never padding, border, background, colour, font or height.
- **Material fields** (`mat-form-field`, `mat-select`, `mat-checkbox`, `mat-slide-toggle`, `matInput`) stay where they are; no new one is added.

## Feedback

Three primitives, three meanings. A local banner, callout, placeholder or spinner is never drawn: `tools/design-tokens/src/feedback-family.spec.ts` fails on it.

- `ds-notice` is **a message about the page or an action**, not tied to one field (a failed save, a warning, a done action, an information). It may offer recovery actions.
- `ds-spinner` says **something is loading**; with `showLabel` it says what.
- `ds-empty-state` says **there is nothing to show here** (empty, no match), or that the content could not be loaded (`tone="error"`), with optional actions.

**`ds-notice` tones** (border: 40 % mix of the fill, background: 12 % mix, 3 px leading edge):

| tone | fill | text | use |
| --- | --- | --- | --- |
| `error` (default) | `--color-error` | `--color-error-strong` | a failed load or save |
| `warning` | `--color-warning` | `--status-waiting-text` | a real warning (unusable files, partial results, legacy contract) |
| `success` | `--color-success` | `--status-success-text` | a done action |
| `info` | `--color-info` | `--color-text` | an informational note |
| `neutral` | none (`--color-divider`, `--color-neutral-500` edge) | `--color-text` | a plain explanation |

`icon` is an optional decorative ligature (`cloud_off` for a failed load, `error`, `warning`, `check_circle`, `info`, or the icon of the cause): when a screen uses icons on its notices, all its notices have one. `heading` is an optional bold first line. Recovery actions (Retry, Reload…) are projected with the `dsNoticeActions` attribute (`<ng-container ngProjectAs="[dsNoticeActions]">` for several) and laid out under the text. Inline content (text, `<span class="ds-mono">`) stays in normal flow. `--color-info-text` is for info text on the page only, never on an info tint.

**Roles and announcements** (one rule, no live region inside another):

| what | role |
| --- | --- |
| `ds-notice` error | `alert` |
| `ds-notice` warning, success, info, neutral | `status` |
| `ds-notice [announce]="false"` (a static explanation present with the page) | none |
| `ds-spinner` | `status`, `aria-live="polite"`, name = `label` |
| `ds-spinner decorative` (inside an element that already announces or is `aria-hidden`) | none, `aria-hidden` |
| `ds-empty-state` / `tone="error"` | `status` / `alert` |

A notice is rendered by an `@if` of the consumer, so it is announced once when it appears; never re-create it on a timer.

An item of a timeline or a history (a chat notice) sets `[announce]="false"`: loading the history must not read out every past error, and the live state is announced by the page's own live channel.

The states of a list page are: loading `ds-spinner showLabel`, empty and no match `ds-empty-state`, failed load `ds-empty-state tone="error"`, action results `ds-notice`.

**`ds-spinner`**: `size` `sm` / `md` / `lg`, `label`, `showLabel` (prints the label next to the circle), `decorative`. Under `prefers-reduced-motion` it turns slowly (1.6 s) instead of stopping.

**`ds-empty-state`**: `heading` (the main message; never `title`, which printed a native tooltip), `hint`, `icon`, `tone` (`neutral` or `error`), `compact` (a panel or a card). Actions are projected content.

**Snackbars** stay on the shared Material adapter: a snackbar is for a transient confirmation of the user's own action, never the only copy of an error that needs an action (use `ds-notice`), and it is opened without `panelClass`.

A class kept on a `ds-*` host is a layout hook only (margin, gap, flex, alignment), never a look.

## Menus and lists

Roles, primitives. A local menu or list look is never drawn: `tools/design-tokens/src/menu-list-family.spec.ts` fails on a hand-written `role="menu"`, `role="listbox"` or `role="option"`, on a `mat-menu` without `ds-menu-panel`, on a hand-made `dl` and on the removed copies.

| role | primitive | use |
| --- | --- | --- |
| menu (`role="menu"`, items `menuitem` / `menuitemcheckbox` / `menuitemradio`) | `ds-kebab-menu` | the actions of a row |
| menu | `<mat-menu class="ds-menu-panel">` | a Material menu with a custom trigger or links (cockpit) |
| menu | `dsMenu` + `dsMenuItem` + `dsMenuSeparator` | an in-place menu whose host owns the open state and the position (user menus) |
| listbox (`role="listbox"`, `option`) | `ds-option-list` | one choice among several; `aria-activedescendant`, the host may drive it |
| popover (`role="dialog"`, non-modal) | `dsPopover` + native `ul` + `dsListButton` | a filter, or several buttons per row (the namespace picker) |
| row buttons of a sheet | `dsListButton` | the actions of a modal bottom sheet |
| list | a native `ul` / `ol` | content: no keyboard, no role |
| definition list | `dl[dsDefinitionList]` | read-only label / value pairs |
| member of a roster | `ds-member-row` | `card` (default) for the admin rosters, `variant="flat"` in a side panel; `avatar` is a person (photo or initials, in their colour) or an agent |

- **Never mix them**: no button inside a `menuitem` or an `option`, no `role="menu"` written by hand, no universal list component.
- **One look for both menu engines**: the Material panel and the in-place `.ds-menu` read the same mixins of `_primitives.scss` (surface, divider border, medium radius, large shadow, 4 px padding; items 36 px, 44 px with a coarse pointer, 14 px text). A group label is `.ds-menu-label`, a trailing state text `.ds-menu-item__meta`, a trailing check `.ds-menu-item__check`, the destructive item of a Material menu `data-variant="danger"`.
- **A read-only identity header** at the top of a menu (avatar, name, secondary line) is `.ds-menu-header` (`__avatar`, `__text`, `__name`, `__detail`).
- **A toggle in a menu** is `[checked]` on a `dsMenuItem` (`menuitemcheckbox` + `aria-checked`); a choice among several is `role="menuitemradio"` + `aria-checked` on a `mat-menu-item`. The trigger of an in-place menu has `aria-haspopup="menu"` and `aria-expanded`.
- **A class kept on a `dsMenu`, `dsPopover` or `dsListButton` host is a layout rule** (position, inset, z-index, transform, min-width, max-height, overflow, margin), never a look.
- **`ds-option-list`**: `aria-selected` is the chosen value (`selected`), never the active row (the active row is the `--active` class and `aria-activedescendant`); a suggestion list has no chosen value. `[focusable]="false"` when a textarea or a chip drives the list (no Tab stop, a press does not move the focus). `layout="columns"` aligns the typed name (code font) and its description; a `dsOptionContent` template fills the text of a row for a host that shows more (a hint, an icon, a tag, an avatar stack), with `.ds-option-list__label`, `__description`, `__muted`, `__icon`.

| key | `dsMenu` | `dsPopover` | `ds-option-list` |
| --- | --- | --- | --- |
| focus on open | first enabled item | decided by the content (the namespace menu focuses its filter) | the listbox takes the focus (the options never do; `aria-activedescendant`) |
| ArrowDown / ArrowUp | next / previous item, wrapping | native | next / previous option, clamped |
| Home / End | first / last item | native | first / last option |
| Enter / Space | the native click of the item | native | pick the active option |
| Escape | `dismissed`, stops there (a drawer or dialog around it stays open) | `dismissed`, stops there | left to the host |
| Tab | `dismissed`, the focus moves on | native Tab order | left to the host |
| on close | the focus goes back to the trigger if it was in the menu | the focus goes back to the trigger if it was inside | the host decides |

The focus goes back to the trigger when the trigger had it; a keyboard opening always gives it (a browser that does not focus a button on click, such as Safari, leaves nothing to go back to, as for `ds-dialog`). The trigger of a popover has `aria-haspopup="dialog"` and `aria-expanded`.

## Panels, cards and sections

One primitive per responsibility. A local surface (border + radius + background) is never drawn: `tools/design-tokens/src/panel-family.spec.ts` fails on it (exemptions with a reason only).

| what | primitive | behaviour | heading |
| --- | --- | --- | --- |
| a side region next to the page | `ds-drawer` | desktop: persistent (pushes the page, no backdrop, focus untouched, not trapped, Escape closes); at or below `mobileBreakpoint`: modal (backdrop, focus in, trapped, restored, Escape / backdrop close) | none |
| what a drawer shows | `ds-side-panel` | none of its own: header + close, body scrolls, footer pinned | `h2` |
| a section of a side panel | `ds-panel-section` | none; the title is focusable by script (`tabindex=-1`) | `h3` |
| the header of a settings page | `ds-section-header` | actions stack below 760 px | `h2` |
| a padded block of a page | `ds-card` | none | optional `h3` |
| the same box on a native element with its own layout | `dsSurface` | none | the element's own |
| an inner block of a page block | `dsSurface="muted"` | none | the element's own |
| a block that is a link or a button | `dsSurface="interactive"` | hover, focus ring | the element's own |
| the header row of a surface panel | `dsSurfaceHeader` | none | `h2` |
| a titled group of fields, no frame | `ds-group` | none | `h3` |
| a block that opens and closes | `ds-disclosure` | `button aria-expanded`, state owned by the host | none |
| a modal dialog | `ds-dialog` (see Dialogs) | modal | dialog title |
| a modal panel from an edge (mobile navigation drawer, bottom sheet) | `ds-modal-panel` | modal: backdrop, focus in, trapped, restored, Escape / backdrop close; every key stops at the panel | the content's own |

- **Persistent or modal is decided by the engine only**: a persistent panel is never `aria-modal` nor trapped, a modal panel always is. `ds-side-panel` and `ds-panel-section` add no role, no focus trap and no initial focus.
- **Heading order**: page `h1` / `h2` -> card, group `h3`; panel `h2` -> section `h3`.
- **A class kept on a `dsSurface` / `dsSurfaceHeader` host or a `ds-card` is a layout rule** (padding, gap, display, overflow, grid, min-width, margin), never a look (background, border, radius, shadow).
- **A status edge is `dsSurfaceEdge` + `--ds-surface-edge-color`; a status message is `ds-notice`.**
- `ds-modal-panel` shares the focus mechanic of `ds-dialog` (tab stops, stack of open modals): only the last modal opened holds the focus, and a focus that lands in a CDK overlay (a Material menu opened from inside the panel) is left alone.
- `ds-entity-card` and `ds-entity-list` are orphans (DS 15, WZ-36931): do not use them.

## Adding a New Component

1. Create `src/lib/components/<name>/<name>.component.ts|scss` (a template file only when the markup is long)
2. Export from `src/index.ts`; add it to `DS_PAGE_KIT` if every page uses it
3. Use only tokens from the contract (`var(--token)` for colours, no colour fallback; a non-colour fallback is allowed), and sizes from the scale
4. Keep the component focused — no business logic, no state management
   A class that a host's template or projected content must wear (a row template, a slot) is global (`_primitives.scss`), never an emulated component rule: the elements a host declares carry the host's style attribute, not the component's.
