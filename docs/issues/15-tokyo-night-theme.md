# Issue #15: Investigate "Tokyo Night" Theme & Dark Graphics Support

> **Status: REFRAMED 2026-11-29 — the owner does not specifically want Tokyo Night; they want to know why 3.2's story window is white where 3.0.166's is dark navy, then a "nice middle ground". Step 15a (`15a-theme-investigation.md`) is that investigation; 15b (the actual palette change) waits for its findings and the owner's pick. The stub below is background only.**
> Do **not** implement yet. Investigate the two visual layers below, answer the open questions, then slice via **Haiku 5.5** (`SCOPE_REVIEW=1`) and `run-warlock3.sh` (`AGY_ENABLE=1`, `AGY_AFTER=3`).

---

## Problem / User Request
Right now everything renders like a "day" style set of graphics. Investigate how to build a cohesive **"Tokyo Night"** styled theme covering both the desktop window chrome and the in-game text/panels/graphics.

---

## Quick Baseline Note Before Investigating
In `desktopApp/src/main/kotlin/warlockfe/warlock3/app/Main.kt` (lines 448–460), `ThemeSetting` (`AUTO`, `DARK`, `LIGHT`) defaults to `AUTO` (`isSystemInDarkTheme()`). When Windows is in Light mode, Warlock automatically picks `JewelTheme.lightThemeDefinition()` and resolves `SkinColor.forMode(isDark = false)` (`light` hex slots).
- Selecting **Dark** in Settings already flips Jewel + `SkinColor` to dark slots — **however**, built-in desktop chrome uses default IntelliJ Dark gray and the bundled `skin.zip` + icons/panels are not styled for a cohesive Tokyo Night look.

---

## Verified Codebase Anchors (Two Visual Layers)

### Layer 1 — Desktop Chrome (Jewel + Nucleus Tao)
- `core/src/commonMain/kotlin/warlockfe/warlock3/core/prefs/ThemeSetting.kt`
  - Enum `ThemeSetting` (`AUTO`, `DARK`, `LIGHT`).
- `desktopApp/src/main/kotlin/warlockfe/warlock3/app/Main.kt` (lines 448–460)
  - Observes `clientSettings.observeTheme()`, computes `darkMode`, updates `appContainer.darkMode`, and passes `isDark = darkMode` into `WarlockDesktopTheme`.
- `compose/src/jvmMain/kotlin/warlockfe/warlock3/compose/desktop/theme/WarlockDesktopTheme.kt`
  - Calls `IntUiTheme(theme = JewelTheme.darkThemeDefinition() / lightThemeDefinition(), styling = ComponentStyling.default())` and wraps `WarlockWindowChrome`.
- `compose/src/jvmMain/kotlin/warlockfe/warlock3/compose/desktop/theme/WarlockWindowChrome.kt`
  - Derives Nucleus Tao window background, border, title bar colors, and content colors from `JewelTheme.globalColors` and `JewelTheme.contentColor`.

### Layer 2 — In-Game Text, Presets, Panels & Graphics (`skin.json` / `skin.zip`)
- `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/SkinObserver.kt`
  - Observes `clientSettings.observeSkinFile()`, falling back to bundled `files/skin.zip` (`Res.readBytes("files/skin.zip")`), and parses via `SkinLoader.parse(bytes)`.
- `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/util/SkinLoader.kt`
  - Supports both standalone `.json` skins and `.zip` archives (`skin.json` + image files referenced via `SkinImage.file`, pre-decoded into bitmaps).
- `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/model/SkinColor.kt`
  - Supports single hex strings or `{ "light": "#...", "dark": "#..." }` objects (`SkinColor.forMode(isDark)`).
- `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/util/SkinPresets.kt`
  - Resolves the `"presets"` section (`toPresets`, `toColorPalette`) and provides `SAFE_DEFAULT_STYLE`.
- Additional color/graphic touchpoints to inspect:
  - `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/ui/window/ScrollbarSkinColors.kt`
  - `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/util/TimeBarColors.kt`
  - `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/components/CompassPreviewSkin.kt`
  - `compose/src/commonMain/composeResources/drawable/` (check which icons are tintable vector XMLs vs fixed-color PNGs like `poisoned.png` / `diseased.png` / compass graphics).

---

## Investigation Tracks & Questions

1. **Inspect bundled `skin.zip`:**
   - Unpack and catalog every top-level key, preset name, compass element, panel style, and bundled image inside the default `skin.zip` (and find where/how `skin.zip` is generated in the repo).
   - Identify everything that still looks "day-styled" even when `ThemeSetting.DARK` is enabled.

2. **Track A — Standalone `tokyo-night-skin.zip` (Zero/Minimal Code Change):**
   - Determine how much of Tokyo Night can live purely in a `.zip` skin loaded via `clientSettings.observeSkinFile()` (presets, window backgrounds, scrollbars, time bars, progress bars, compass graphics, status icons).
   - Reference Tokyo Night palette:
     - Background / Chrome: `#16161e` (bg-dark), `#1a1b26` (bg), `#24283b` (storm/surface), `#292e42` (selection/highlight)
     - Muted / Borders: `#565f89`, `#3b4261`
     - Foreground Text: `#c0caf5` (primary), `#a9b1d6` (secondary)
     - Accents: `#7aa2f7` (blue), `#7dcfff` (cyan), `#bb9af7` (purple), `#9ece6a` (green), `#e0af68` (yellow), `#f7768e` (red), `#ff9e64` (orange)

3. **Track B — Custom Jewel Chrome (`WarlockDesktopTheme` / `ThemeSetting`):**
   - Check Jewel's `JewelTheme.darkThemeDefinition(...)` / `GlobalColors` / `ComponentStyling` API to see whether title bars, tab strips, menus, dialogs, buttons, and dock dividers can cleanly accept Tokyo Night colors (`#16161e` / `#1a1b26` / `#24283b` / `#7aa2f7`).
   - Decide whether Tokyo Night belongs as a new `ThemeSetting` option (e.g., `TOKYO_NIGHT` alongside `AUTO`/`DARK`/`LIGHT`), a separate theme/chrome preset selector, or optional chrome color tokens inside `skin.json`.

4. **Track C — Drawables & Panel Contrast Audit:**
   - Check every drawable in `composeResources/drawable/` and panel widget renderer (`PanelImage`, `CompassView`, status bar icons, roundtime/casttime bars) for hardcoded light-background assets or untinted PNGs/vectors on `#1a1b26` / `#16161e`.

---

## Proposed Future Slicing (After Investigation)
- **Slice `#15a` — Investigation Findings + `tokyo-night-skin.zip` Prototype:**
  - Document findings on `skin.zip` keys, Jewel theming API, and drawable audit; deliver a loadable `tokyo-night-skin.zip` (with dark-friendly assets/colors).
- **Slice `#15b` — Desktop Chrome Theme Support & Tests (`<= 300` prod lines, via Haiku 5.5 + `run-warlock3.sh`):**
  - Extend `ThemeSetting` / `WarlockDesktopTheme` / `WarlockWindowChrome` (or skin chrome overrides) and settings UI if Track B is needed, plus unit/UI tests.
