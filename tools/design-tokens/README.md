# design-tokens: style guardrails for the design system

ESLint 9 lints the **SCSS** of `apps/**` and `libs/**` for three things that break the design system, and a report
counts them per Nx project (WZ-36917, DS 01 of WZ-36890). The tool is ESLint, not Stylelint (decision of 2026-12-22):
ESLint is already the repository linter, and its *bulk suppressions* give the baseline.

There is no SCSS parser in ESLint, so this project ships a small ESLint *language* for SCSS built on `postcss-scss`
(`src/scss-language.cjs`) and three rules (`src/rules/`), registered by `src/plugin.cjs` as `design-tokens`.

## Scope

- Linted: `apps/**/*.scss` and `libs/**/*.scss` (not `dist/`, not `node_modules/`). There is no exclusion of `apps/` or `libs/`.
- Config: `eslint.design-tokens.config.mjs` at the repository root. It is separate from `eslint.config.js`, so the
  existing `lint` targets and `validate-ts` are unchanged.
- Not linted (possible follow-up): styles written inline in components (`styles: [...]`) and SCSS `$variables`
  (compile-time values: `$x: #fff` is ignored, `rgba($c, .5)` is not a literal).

## Rules

| Rule | Reports | Wrong | Right |
| --- | --- | --- | --- |
| `design-tokens/no-literal-color` | a hex colour, a colour function without `var()`, a named colour | `color: #fff`, `background: rgba(0,0,0,.4)`, `border-color: red` | `color: var(--color-text)`, `hsl(var(--h) 60% 45%)`, `transparent`, `currentColor` |
| `design-tokens/no-color-fallback` | a colour as the fallback of `var()` | `var(--color-success, #34c759)` | `var(--color-success)`; a non-colour fallback such as `var(--radius-md, 0)` is fine |
| `design-tokens/no-undefined-token` | `var(--x)` where `--x` is defined nowhere | `var(--shadow-md)` with no `--shadow-md` | define `--shadow-md` in the tokens, or fix the name |

`var(#{$name})` (SCSS interpolation) cannot be resolved and is skipped.

### What counts as a definition

The token index (`src/token-index.cjs`) is read from the repository, nothing is listed by hand:

1. every `--x:` declaration in any `*.scss` of `apps/` and `libs/` (token sources, local variables of a component);
2. every `[style.--x]` binding in `*.html` and `*.ts` of the same roots (for instance `--presence-hue`);
3. the third-party contracts of `third-party-tokens.json`: today only `--mat-` (Angular Material 22). `--mdc-*` names
   are inoperative since Material 22 (nothing reads them), so they are reported as undefined (WZ-36922).

To add a third-party contract, add `{ "prefix": "--x-", "reason": "..." }` to `third-party-tokens.json`. The reason is
mandatory and the change is reviewed: an entry silences the third rule for a whole prefix.

### Token sources (the only exemption)

`apps/client/src/app/styles/colors.scss` and `apps/client/src/app/styles/typography.scss` define the palette, so they
are exempt from `no-literal-color` and `no-color-fallback` (and only those). The list is in
`eslint.design-tokens.config.mjs`, with the reason next to it. Everything else is linted.

### Justified exceptions

A literal that must stay (for example a brand colour imposed by a third party) is allowed with a comment that says why.
Without `-- reason`, the directive itself is an error.

```scss
.logo {
  /* eslint-disable-next-line design-tokens/no-literal-color -- brand colour imposed by the partner guidelines */
  color: #1a73e8;
}
```

`eslint-disable`, `eslint-enable` and `eslint-disable-line` work the same way.

## Commands

| Goal | Command |
| --- | --- |
| Report per Nx project (Markdown table on stdout) | `pnpm lint:styles` (or `node tools/design-tokens/src/report.cjs`) |
| Same, with a JSON file | `pnpm lint:styles --json design-tokens-report.json` |
| Same, failing on anything not in the baseline | `pnpm lint:styles --fail-on-new` |
| Raw ESLint output | `pnpm eslint -c eslint.design-tokens.config.mjs "apps/**/*.scss" "libs/**/*.scss"` |
| Seed or refresh the baseline | same, plus `--suppress-all --suppressions-location tools/design-tokens/baseline.json` |
| Prune the baseline after fixing debt | same, plus `--prune-suppressions --suppressions-location tools/design-tokens/baseline.json` |
| Unit tests | `pnpm nx test design-tokens` |

The report never fails on a violation by default (exit 0); CI passes `--fail-on-new`. Exit 1 only with `--fail-on-new`;
exit 2 means the tool crashed or an SCSS file could not be parsed.

## Baseline and diff mode

The baseline is an ESLint *suppressions* file, `tools/design-tokens/baseline.json`:
`{ "<file>": { "<rule>": { "count": n } } }`. A file/rule is covered while its violations are `<= count`; above the
count, all of its violations count as **new** (this is ESLint's own rule). The Node API of ESLint does not apply the
file, so `report.cjs` applies the same rule itself (`src/diff.cjs`).

**The baseline is committed since DS 02 (WZ-36918) and empty since DS 16 (WZ-36987)**: the colour debt is cleared, so
any colour fallback or literal colour fails at once. A literal that must stay is justified in place with
`eslint-disable-next-line … -- reason` (see Justified exceptions); the baseline is never refilled. There is no
`no-undefined-token` entry: an undefined token fails at once.

In CI (`validate.yml`, job `validate-ts`):

1. `Design token report (blocking on new violations)`: runs the report on the whole scope with `--fail-on-new`, writes
   the table to the step summary and the JSON `design-tokens-report` artifact. A violation not covered by the baseline
   fails the step; the existing debt stays listed.
2. `Design token baseline must not grow`: `src/check-baseline.cjs --base origin/<base>` fails when the committed
   baseline gained a file, a rule or a higher count compared with the base branch. The debt only goes down.

## Guardrail on (WZ-36918, DS 02)

The baseline was seeded in the same pull request as the token fixes (the guard accepts the first appearance of the
file, it is visible in review), and `--fail-on-new` is on in CI: a new violation fails the build, the existing debt is
only reported. From then on the guard makes any growth of the baseline fail. Fix debt, then run the "Prune" command:
the counts only decrease.

## Known limits

- Named colours are detected by name, except in properties that hold identifiers (`font-family`, `content`,
  `animation-name`, ...): `font-family: Georgia` is not a colour. Add the property to
  `PROPERTIES_WITHOUT_NAMED_COLORS` in `src/color.cjs` if a false positive appears.
- The runtime files are CommonJS (`.cjs`) so that Jest can load them and `node` can run them without a build.
