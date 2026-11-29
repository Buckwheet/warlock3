# Step 15a findings: why 3.2's story window is white and 3.0.166's is navy

## Status (read first)
- Tag 3.0.166 = 3fad7fac.
- `git show 3.0.166:compose/skin/skin.json` FAILED: "path 'compose/skin/skin.json' exists on disk, but not in '3.0.166'" (exit 128). Equivalent used: `3.0.166:compose/src/commonMain/composeResources/files/skin.json` (no `presets` key). Owner to confirm this mapping.

## Source map
| Role | 3.0.166 path | HEAD path |
|---|---|---|
| Default skin | `compose/src/commonMain/composeResources/files/skin.json` (path differs at 3.0.166; equivalent used) | `compose/skin/skin.json` (packed by `compose/build.gradle.kts:233-242`) |
| Preset defaults | `core/src/commonMain/kotlin/warlockfe/warlock3/core/prefs/repositories/PresetRepository.kt:35-40` (`defaultStyles`) | `core/src/commonMain/kotlin/warlockfe/warlock3/core/prefs/repositories/PresetRepository.kt` (no defaults); `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/util/SkinPresets.kt:15-19` |
| Material theme | `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/ui/theme/Color.kt`, `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/ui/theme/Theme.kt:74` | `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/ui/theme/Color.kt` (content not read yet), `compose/src/mobileMain/kotlin/warlockfe/warlock3/compose/ui/theme/Theme.kt` |
| Desktop theme wiring | `desktopApp/src/main/kotlin/warlockfe/warlock3/app/Main.kt:314-323` | `desktopApp/src/main/kotlin/warlockfe/warlock3/app/Main.kt:448-460` |

## Questions (answers follow in later sections)

## Q1: 3.0.166 navy
Mechanism: the "default" preset's backgroundColor (saved preset replacing the built-in default per key, else defaultStyles). Hex: text #F0F0FF, background #191932 (PresetRepository.kt:39 at 3.0.166).
Order: saved "default" preset (if any) replaces the default per key (PresetRepository.kt:20); else defaultStyles (GameView.kt:115).
Skin: 3.0.166 skin.json has no presets key, so it cannot change the navy.
Game-sent colors: PresetHandler.kt:10-16 sets no color. SkinHandler.kt only builds a DialogObject.Skin (id/name/controls/geometry), no color. WraythColor (settings/WraythColor.kt) is only a palette entry in WraythSettings.kt:17, not applied to the story background.
Window settings default: WindowSettingsEntity.kt:22 `backgroundColor: WarlockColor` with `@ColumnInfo(defaultValue = "-1")` at line 21 (field at :22); not applied to the story window navy by GameView.kt:115-128.
Light/dark: navy is the same in OS light and OS dark (Main.kt:314-323 selects only Jewel/Material chrome).

## Q2: HEAD white
Layer order for the story window's base style, from `resolveBaseStyle` (WindowRegistryImpl.kt:435). The ordered list of layers, first match wins per attribute (merger `resolve(...)` at WindowRegistryImpl.kt:443):
1. `charBase.resolveRefs(palette)` (WindowRegistryImpl.kt:445)
2. `charLegacy?.toLayer()` (WindowRegistryImpl.kt:446)
3. `globalBase.resolveRefs(palette)` (WindowRegistryImpl.kt:447)
4. `globalLegacy?.toLayer()` (WindowRegistryImpl.kt:448)
5. `skin["default"]?.toLayer()` (WindowRegistryImpl.kt:449)
6. `SAFE_DEFAULT_STYLE.toLayer()` (WindowRegistryImpl.kt:450)

`baseStyle` combines character base, character legacy, global base, global legacy, and `skinPresets` (WindowRegistryImpl.kt:292-300), then calls `resolveBaseStyle`. `skinPresets` is `skin` (SkinObserver.kt:24: `skinFile?.let { readSkinFile(it) } ?: Res.readBytes("files/skin.zip")`; `compose/build.gradle.kts:233-242` zips `skin/`) combined with `darkMode` (AppContainer.kt:134 `val darkMode = MutableStateFlow(false)`; :136 `combine(skin, darkMode) { skinMap, isDark -> skinMap.toPresets(isDark) }`). `darkMode` is set in `Main.kt:448-455`: `observeTheme().collectAsState(ThemeSetting.AUTO)` (:448), `AUTO -> isSystemInDarkTheme()` (Main.kt:451), `LIGHT -> false` (:452), `DARK -> true` (:453), pushed to `appContainer.darkMode` at :455. `ThemeSetting` is `AUTO, DARK, LIGHT` (ThemeSetting.kt:3-7). `SkinPresets.kt:22-31` `SkinObject.toStyleDefinition(isDark)` uses `color.forMode(isDark)` (:24) and `background.forMode(isDark)` (:25); `SkinColor.forMode` (SkinColor.kt:30) returns `dark ?: light` when dark, `light ?: dark` when light. `SAFE_DEFAULT_STYLE` (SkinPresets.kt:15-19) is text `#F0F0FF`, background `#1E1F22` (safety net only, below the skin).

Story window (`skin.json:4`, `"default"`): color light `#1E1F22` / dark `#F0F0FF`; background light `#FFFFFF` / dark `#1E1F22`. So under HEAD, the light background is WHITE. The `"default"` preset is dropped from the preset map (WindowRegistryImpl.kt:285 `- "default"`) and only feeds the base style. (For contrast: `command` background light `#E0E0E0`/dark `#3A3A3E` at skin.json:6; `roomName` text light `#FFFFFF`/dark `#1E1F22`, background light `#1565C0`/dark `#82B1FF` at skin.json:10.)

Which layer wins (first non-null in the list wins, per attribute):
- (a) No user base saved: character/global bases are empty layers; legacy presets are absent; the skin's `"default"` (skin.json:4) wins (WindowRegistryImpl.kt:449). Result: light background #FFFFFF, dark background #1E1F22.
- (b) A saved character base background (WindowRegistryImpl.kt:445): the character base wins over the skin and everything below. Result: character's saved background.
- (c) A saved global base (WindowRegistryImpl.kt:447): global base wins over the skin (:449) and SAFE_DEFAULT_STYLE, but loses to any character base/legacy. Result: global's saved background.

## Q3a: text presets and story window

| Element | 166 value + cite | HEAD light + cite | HEAD dark + cite |
|---|---|---|---|
| default text | #F0F0FF (PresetRepository.kt:38) | #1E1F22 (skin.json:4) | #F0F0FF (skin.json:4) |
| default background (story) | #191932 (PresetRepository.kt:39) | #FFFFFF (skin.json:4) | #1E1F22 (skin.json:4) |
| command text | #FFFFFF (PresetRepository.kt:45) | no key (skin.json:6) | no key (skin.json:6) |
| command background | #404040 (PresetRepository.kt:46) | #E0E0E0 (skin.json:6) | #3A3A3E (skin.json:6) |
| bold text | #FFFF00 (PresetRepository.kt:42) | #D49200 (skin.json:5) | #FFFF00 (skin.json:5) |
| echo text | #FFFF80 (PresetRepository.kt:49) | #546E7A (skin.json:7) | #B0BEC5 (skin.json:7) |
| error text | #FF0000 (PresetRepository.kt:52, via red=0xFF) | #C62828 (skin.json:8) | #DB5C5C (skin.json:8) |
| link text | #ADD8E6 (PresetRepository.kt:55), underline true (PresetRepository.kt:56) | #2962FF (skin.json:9), underline true (skin.json:9) | #82B1FF (skin.json:9), underline true (skin.json:9) |
| roomName text | #FFFFFF (PresetRepository.kt:60) | #FFFFFF (skin.json:10) | #1E1F22 (skin.json:10) |
| roomName background | #0000FF (PresetRepository.kt:61) | #1565C0 (skin.json:10) | #82B1FF (skin.json:10) |
| speech text | #80FF80 (PresetRepository.kt:65) | #1E9E40 (skin.json:11) | #6EE787 (skin.json:11) |
| thought text | #FF8000 (PresetRepository.kt:68) | #7E57C2 (skin.json:12) | #B39DDB (skin.json:12) |
| watching text | #FFFF00 (PresetRepository.kt:71) | #4E837A (skin.json:13) | #84ADA6 (skin.json:13) |
| whisper text | #80FFFF (PresetRepository.kt:74) | #0277BD (skin.json:14) | #4FC3F7 (skin.json:14) |
| mono | font only, Monospace (PresetRepository.kt:58) | none | none |

Story window uses presets['default'] (166: GameView.kt:115; HEAD: WindowRegistryImpl.kt:445-450).

Rows for the other text windows: they use the same "default" unless a window setting overrides it. That override is UNVERIFIED until Q1's WindowSettingsEntity read is confirmed (see slice 2 doc).

## Q3b: bars, panels, chrome, scrollbar, command input

| Element | 166 value + cite | HEAD light + cite | HEAD dark + cite |
|---|---|---|---|
| health bar | #800000 (skin.json:8) | #D33F3C (skin.json:24) | #E0524F (skin.json:24) |
| health2 bar | #800000 (skin.json:19) | #D33F3C (skin.json:35) | #E0524F (skin.json:35) |
| health background | #888888 (skin.json:9) | #C6C6BE (skin.json:25) | #2C2F34 (skin.json:25) |
| mana bar | #0000FF (skin.json:31) | #2A6FC2 (skin.json:47) | #2D7DD2 (skin.json:47) |
| mana background | #888888 (skin.json:32) | #C6C6BE (skin.json:48) | #2C2F34 (skin.json:48) |
| stamina bar | #D0982F (skin.json:41) | #C9930F (skin.json:59) | #F2C039 (skin.json:59) |
| stamina background | #888888 (skin.json:42) | #C6C6BE (skin.json:60) | #2C2F34 (skin.json:60) |
| spirit bar | #CCCCCC (skin.json:52) | #7E54C8 (skin.json:71) | #9B72E0 (skin.json:71) |
| spirit background | #888888 (skin.json:53) | #C6C6BE (skin.json:72) | #2C2F34 (skin.json:72) |
| progressBar | UNVERIFIED: 166 skin.json has no `progressBar` key (grep -iE "progressBar|roundtime|casttime|scrollbar|gameChrome|indicator" on 3.0.166 skin.json returned no matches) | #546E8C bar / #C6C6BE bg (skin.json:88-89), color #FFFFFF (skin.json:87) | #7C97B6 bar / #2C2F34 bg (skin.json:88-89), color #FFFFFF (skin.json:87) |
| roundtime | UNVERIFIED: 166 skin.json has no `roundtime` key (same grep result) | bar #E03C31 / color #E03C31 (skin.json:92-93) | bar #C5483F / color #CF6259 (skin.json:92-93) |
| casttime | UNVERIFIED: 166 skin.json has no `casttime` key (same grep result) | bar #3871B7 / color #3871B7 (skin.json:96-97) | bar #3F7CC5 / color #5B9BD6 (skin.json:96-97) |
| gameChrome panel background | UNVERIFIED: 166 skin.json has no `gameChrome` key (same grep result) | #FCFCFD (skin.json:288) | #1B1E24 (skin.json:288) |
| gameChrome entryBackground (command input) | UNVERIFIED: 166 skin.json has no `gameChrome` key (same grep result) | #FFFFFF (skin.json:300); confirmed as the command-input default background via `grep -rn entryBackground compose/src` -> DesktopWarlockEntry.kt:118 `?: gameChrome.entryBackground` (GameChrome.kt:103) | #0A0C0F (skin.json:300); same cite |
| scrollbar gutter | UNVERIFIED: 166 skin.json has no `scrollbar` key (same grep result) | #808080 (skin.json:314), ScrollbarSkinColors.kt default track #1A808080 | #808080 (skin.json:314), ScrollbarSkinColors.kt default track #1A808080 |
| scrollbar thumb | UNVERIFIED: 166 skin.json has no `scrollbar` key (same grep result) | #E6000000 (skin.json:315); ScrollbarSkinColors.kt default thumb #59808080 | #E6D8D2C4 (skin.json:315); ScrollbarSkinColors.kt default thumb #59808080 |
| window chrome (Jewel) | JewelTheme.lightThemeDefinition()/darkThemeDefinition(), no custom colors (Main.kt:319-323); no WindowChrome file (`git grep -l WindowChrome 3.0.166` returned nothing) | Jewel panel background + Jewel border normal + Jewel content color, via WarlockWindowChrome.kt (background = JewelTheme.globalColors.panelBackground; border = JewelTheme.globalColors.borders.normal; content = JewelTheme.contentColor) | same (dark: Jewel dark theme) |
| time bars (TimeBarColors.kt) | UNVERIFIED: 166 has no roundtime/casttime skin keys; 166 does not have TimeBarColors.kt | light: roundTime bar/text #E03C31, castTime bar #3871B7 / text #3871B7; fallbacks roundtimeBarOnDark/roundtimeTextOnDark/castBarOnDark/castTextOnDark in TimeBarColors.kt; resolved against entryBackground luminance (TimeBarColors.kt) | dark: roundTime bar #C5483F / text #CF6259, castTime bar #3F7CC5 / text #5B9BD6 (TimeBarColors.kt fallbacks mirror skin.json:92-93,96-97) |

Notes: HEAD health2 bar/background (skin.json:35-36) are identical to health (skin.json:24-25), confirmed by re-reading. ScrollbarSkinColors.kt: gutter/thumb resolved via `children[name].color.forMode(isDark)`, falling back to IntelliJ track/thumb (#1A808080 / #59808080) when a skin omits the section. TimeBarColors.kt: `timeBarColors(entryBackground)` resolves roundtime/casttime by the entryBackground's luminance, not the app theme.

## Q4: why the owner sees white

`darkMode` is derived in Main.kt:449-454: `AUTO -> isSystemInDarkTheme()`, `LIGHT -> false`, `DARK -> true`. Default `ThemeSetting.AUTO` (Main.kt:448). `AppContainer.kt:134` initializes `darkMode` to `false` and `Main.kt:455` pushes the value in a `LaunchedEffect`, so the skin's light slot is used until that runs. `SkinPresets.kt:22-25` picks the dark or light slot via `SkinColor.forMode` (SkinColor.kt:30). The style chain (WindowRegistryImpl.kt:445-450) is char base, char legacy, global base, global legacy, skin "default", SAFE (SAFE_DEFAULT_STYLE #1E1F22 bg, :15-19 SkinPresets.kt); first match wins per attribute. `skin.json:4`: light background `#FFFFFF`, light text `#1E1F22`; dark background `#1E1F22`, dark text `#F0F0FF`. `PresetHandler.kt:10-16`: game `<preset>` tags set no color (only a style name).

| OS theme | ThemeSetting | darkMode (Main.kt:449-454) | story bg slot | story text slot | Result |
|---|---|---|---|---|---|
| Light | AUTO | false | light #FFFFFF | light #1E1F22 | WHITE (owner's case) |
| Dark | AUTO | true | dark #1E1F22 | dark #F0F0FF | charcoal, not white |
| any | LIGHT | false | light | light | WHITE |
| any | DARK | true | dark #1E1F22 | dark #F0F0FF | charcoal |

A saved character or global base (WindowRegistryImpl.kt:445 or :447) overrides the skin slot, so a saved background of white also gives white. This is UNVERIFIED for the owner's machine.

Conclusion: "Forced DARK shows #1E1F22 charcoal with #F0F0FF text, not navy #191932." Row values cite skin.json:4.

## Q5: recommendation

Proposed middle-ground values, each tied to its table row (Q3a). This is a proposal only, not validated against the owner's taste.

- default background dark: #191932 (row "default background (story)", Q3a). 166 value from PresetRepository.kt:39 (3.0.166); the owner calls this look good. Proposed for the dark slot.
- default text dark: keep #F0F0FF (row "default text", Q3a) — proposal: no change; 166 value (PresetRepository.kt:38) and HEAD dark slot already agree.
- light slots: keep unchanged (row "default background (story)" and "command background", Q3a). Light background stays #FFFFFF (skin.json:4); command light stays #E0E0E0 (skin.json:6).
- command dark background: proposal #404040 (row "command background", Q3a). 166 value (PresetRepository.kt:46); HEAD dark is #3A3A3E (skin.json:6). A muted navy-grey midpoint between the two is defensible; #404040 is the 166 value and is a proposal, not a validated choice.
- SAFE_DEFAULT_STYLE background: proposal to match the dark default, #191932 (SkinPresets.kt:18). It only applies when no skin is loaded (BaseStyleCascadeTest.kt:37,44,59 confirm asserts use SAFE_DEFAULT_STYLE symbolically, not the literal #1E1F22, so the tests still pass). Alternative: keep #1E1F22.

### 15b edit list

Expected 2-4 lines (one line per edit). 15b is NOT part of 15a and changes nothing in this doc; no production or test file is edited by 15a.

- compose/skin/skin.json:4 — dark background: #1E1F22 -> #191932 (proposal).
- compose/src/commonMain/kotlin/warlockfe/warlock3/compose/util/SkinPresets.kt:18 — SAFE_DEFAULT_STYLE backgroundColor: #1E1F22 -> #191932 (proposal; if the match proposal is taken).
- compose/skin/skin.json:6 — command dark background: #3A3A3E -> #404040 (proposal; if the proposal is taken).

Line count: 3 lines (one per file edit above).

Note: 15b edits nothing here; this section is documentation only. Do not edit any production file in 15a.
