SIZE_GUARD_MAX: 120
# Step 15b: navy default background for the dark theme (the 3.0.166 look)   [spec v1, owner-approved 2026-11-29]
## Problem
Release 3.0.166 showed the story window on a navy background (`#191932`, text `#F0F0FF`); 3.2 shows white (light slot) or charcoal `#1E1F22` (dark slot). The investigation is in `docs/issues/15a-findings.md` (Q1 for 3.0.166, Q2 and Q5 for 3.2). The owner wants the navy.
## Decisions (owner-approved; implement exactly these)
1. In `compose/skin/skin.json`, the `default` preset's DARK background changes from `#1E1F22` to `#191932` (line 4, `"background": { "light": "#FFFFFF", "dark": ... }`). The light background stays `#FFFFFF`. Nothing else in the file changes: the `roomName` text color `#1E1F22` on line 10 is a TEXT color and stays.
2. `SAFE_DEFAULT_STYLE.backgroundColor` in `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/util/SkinPresets.kt` (line 18) changes from `#1E1F22` to `#191932`, so the fallback used when no skin is loaded matches the dark default. Its text color stays.
3. No new setting, no change to any other color (command input, bars, chrome, scrollbars) and no change to the Settings UI.
## Required tests (each asserts presence AND absence)
- the bundled default skin (the same `compose/skin/skin.json` the app packs into `skin.zip`; reuse the way existing tests load a skin, for example the helpers in `compose/src/commonTest/kotlin/SkinJsonTest.kt`) resolves its `default` preset to background `#191932` in dark mode and `#FFFFFF` in light mode, and its dark background is NOT `#1E1F22`;
- `SAFE_DEFAULT_STYLE.backgroundColor` equals `#191932` and is NOT `#1E1F22`;
- the existing tests (`SkinJsonTest`, `BaseStyleCascadeTest`) still pass unchanged.
## Mutation requirement (the reviewer will check this)
Reverting EITHER edit (the `skin.json` dark background, or `SAFE_DEFAULT_STYLE`) must make a named test fail. The final report names the killing test for each.
## Acceptance criteria
- Production diff <= 4 lines (two one-line edits); total diff <= 120 lines; `git diff --check` clean; `ktlintCheck` clean.
- The project's full check passes: `./gradlew :core:jvmTest :wrayth:jvmTest :telnet:jvmTest :compose:jvmTest :desktopApp:test :desktopApp:compileKotlin ktlintCheck -PiosSkip=true --console=plain`.
## Explicit boundaries
- Do not touch anything but the two lines above and the new test(s). Not `desktopApp/`, not the Settings UI, not `DesktopTextStyleEditor.kt` / `TextStyleEditor.kt` (their preview default `0xFF1E1F22` is a separate decision), not build files, not docs.
- Stay in your worktree on your own branch; never run `ssh`, `scp`, `git push`, or live-character commands. Commit your finished work on the branch.
