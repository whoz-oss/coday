# Brand sources of the app icons

Vector sources of the PWA icons in `../public/`. They are not served.

- `icon.svg` produces `icon-192.png`, `icon-512.png` and `apple-touch-icon.png` (symbol only, full-bleed navy).
- `icon-maskable.svg` produces `icon-maskable-512.png` (symbol inside the 80 % safe circle, for Android adaptive shapes).
- Colours: navy `#182958`, white `#fff`, cyan `#49d6ea`.
- The navy must stay equal in `public/manifest.json` (`theme_color`, `background_color`), `src/index.html`
  (`<meta name="theme-color">`, initial value only: at runtime the meta follows the skin) and the `--color-brand-navy` / `--color-brand-cyan` tokens of `src/app/styles/colors.scss`.
- Do not reformat the SVG files.
