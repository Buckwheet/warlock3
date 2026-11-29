# Issue #17: The theme setting (Auto / Dark / Light) is hard to find

> **Status: WITHDRAWN 2026-11-29. The owner found the setting (General Settings, "Select theme") and does not want it changed. Kept for the record only; do not implement.**

## Problem
The owner could not find where to switch from the current (white) look to the dark theme and wondered if the control was not exposed. It is exposed, but poorly discoverable. On the desktop it is the "Select theme" radio group on the **General Settings** page (`compose/src/jvmMain/kotlin/warlockfe/warlock3/compose/desktop/ui/settings/DesktopGeneralSettingsView.kt`, around lines 236-246), near the bottom of a long page below the script-directory list, labelled with the raw enum names `AUTO`, `DARK`, `LIGHT` (`ThemeSetting.entries`, `core/.../prefs/ThemeSetting.kt`). There is no preview and no menu entry. The default is `AUTO`, which follows the operating system, so with Windows in light mode the app is white and nothing hints that a dark theme exists.

## Verified anchors
- Setting and storage: `core/.../prefs/ThemeSetting.kt` (`AUTO`, `DARK`, `LIGHT`); `core/.../prefs/repositories/ClientSettingRepository.kt:74` (`observeTheme`, default `AUTO`) and `:164` (`putTheme`).
- Applied at `desktopApp/.../app/Main.kt:448-455` (`AUTO -> isSystemInDarkTheme()`).
- UI: `DesktopGeneralSettingsView.kt` (the "Select theme" `RadioButtonRow` group); mobile equivalent `compose/src/mobileMain/.../ui/settings/GeneralSettingsView.kt:334`.

## Open design decisions (confirm with the owner before slicing)
1. **Where:** keep it on the General Settings page but move it to the top under an "Appearance" heading, and/or add a quick menu entry (for example View -> Theme) so it needs no settings page at all?
2. **Labels:** "Match system", "Dark", "Light" instead of the raw enum names?
3. **First-run hint:** should a dark option be offered when the app first starts?
4. **Live effect:** does the theme change apply immediately (it appears to: `Main.kt` observes the setting) and is that stated next to the control?
