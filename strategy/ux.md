# UX

How Coday must feel to use. These principles apply to every screen, whatever implements it.

## Principles

1. **Conversation first.** The case is the main interface. Other screens exist to configure the system or to
   supervise work, not to replace the conversation.
2. **Show what agents do.** The user can always see who is acting, what is running and what has changed. A long
   action shows progress, a finished action shows its result.
3. **The human stays in control.** Running work can always be stopped. A destructive or irreversible action asks for
   confirmation and says what it will do.
4. **Same thing, same way.** A list, a form, a detail view, a deletion or an error looks and behaves the same
   everywhere. Reuse an existing pattern before creating a new one.
5. **Calm and dense.** Content before decoration. Show the useful information without extra steps; hide advanced
   options rather than remove them.
6. **Explain failures.** An error says what happened and what the user can do next, in plain words, never only a code
   or a stack trace.
7. **Honest states.** Loading, empty, no-match and error states are designed, never left blank.
8. **Words are the product's.** Interface text is in English, short and specific, and uses the names of the product
   concepts. A button names its action ("Delete agent", not "OK").

## Constraints

- **One design system.** Every screen is built from the design system: its tokens, its type scale and its components.
  When a need is not covered, extend or complete the design system so the next screen can reuse it; never style a
  screen on its own. Keeping to it keeps the product consistent and lets its look evolve in one place. Its rules are
  in [Design system](#design-system).
- **Shallow navigation.** Any screen is at most three levels from the main view, and every screen has its own URL.
- **Desktop first, mobile capable.** The browser on desktop is the main target. On a phone, following a case,
  answering it and stopping work must stay fully usable; configuration may be less comfortable.
- **Feedback in under a second.** Every action shows a visible reaction at once, even when its result takes longer.
- **Keyboard and contrast.** Every action can be done with the keyboard, and text stays readable in light and dark
  themes. The detailed rules are in [Accessibility and sizing](#accessibility-and-sizing).
- **Nothing lost silently.** Leaving a screen or losing the connection never discards the user's input or hides an
  agent's result.

## Accessibility and sizing

These rules apply to every new or migrated screen. They are what the migrations bring the product to; they do not
state that the product already complies with them.

- **Visible focus.** Every interactive element shows a visible focus, in every skin and in every mode.
- **Keyboard.** Everything works with the keyboard, in a logical order, with no keyboard trap.
- **Status beyond colour.** A status is never shown by colour alone: it also has a word, an icon or a shape.
- **Contrast.** Text and meaningful non-text elements meet WCAG AA contrast in the six combinations of skin and mode
  (three skins, light and dark).
- **Zoom.** Zooming or enlarging the text never hides or cuts content.
- **Text sizes.**
  - Running text, form fields and action labels are at least 14 px.
  - Long reading, the conversation in particular, is 16 px by default.
  - Metadata and secondary labels are at least 12 px.
  - Essential information is never available only in small text.
- **Target sizes.** An activatable area is at least 32 × 32 px on desktop and at least 44 × 44 px for touch. The size
  is that of the activatable area, not of the glyph or icon it contains.
- **Nature of these thresholds.** They are product conventions, not WCAG typographic minima. They are reference
  values in CSS pixels that must keep working with zoom and text-size preferences; they do not require rigid `px`
  units in code.
- **Exceptions.** A denser size is an explicit, written exception, submitted to the developers and a designer for
  validation. A run never decides an exception on its own.

## Design system

### Decisions

- **One design system.** The product has a single `ds-*` design system.
- **Tokens.** SCSS is the source of the tokens. A new token follows the DTCG naming and structure, written in SCSS.
  There is no pipeline from DTCG JSON to SCSS.
- **Skins.** The Whoz OSS, Industry and Terminal skins are kept. Whoz OSS is the default skin of AgentOS, Factory
  Cockpit and Welcome on first launch. A preference already saved is kept. The skin does not change how the light,
  dark and system modes work.
- **Angular Material.** It is kept, behind one shared adapter to the design system tokens. The adapter is reversible (`libs/design-system/src/styles/_material-adapter.scss`).

### Validation and contribution

Changes to the shared contract of the design system are validated by the developers and a designer.

1. **Reuse first.** Reusing an existing token or primitive needs no design system arbitration.
2. **Justify an addition.** A request to create or change a shared token or primitive explains the need, why the
   existing ones do not fit, and the impact on the three skins.
3. **Validate the shared contract.** The developers and a designer validate the change, and this validation is
   traced before the change is merged.
4. **Check.** The change is checked in the six combinations of skin and mode, and against the rules of
   [Accessibility and sizing](#accessibility-and-sizing).

### Handoff to design

After each merged lot, a run produces a delta so that Figma can be resynchronised. The delta is written in design
words, with no code path and no link. It lists the tokens and primitives that were added, changed or renamed, and the
ones that must be removed.

Two states are kept apart:

- **Delta produced.** The run has written the delta.
- **Figma synchronised.** The design side has confirmed it, with a proof such as the Figma version or a written
  confirmation. A run never reports this state without that proof.

### Source

Decided in WZ-36890 and WZ-36916 (2026-12-22). Later changes to the shared contract are validated by the developers
and a designer.
