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
  screen on its own. Keeping to it keeps the product consistent and lets its look evolve in one place.
- **Shallow navigation.** Any screen is at most three levels from the main view, and every screen has its own URL.
- **Desktop first, mobile capable.** The browser on desktop is the main target. On a phone, following a case,
  answering it and stopping work must stay fully usable; configuration may be less comfortable.
- **Feedback in under a second.** Every action shows a visible reaction at once, even when its result takes longer.
- **Keyboard and contrast.** Every action can be done with the keyboard, and text stays readable in light and dark
  themes.
- **Nothing lost silently.** Leaving a screen or losing the connection never discards the user's input or hides an
  agent's result.
