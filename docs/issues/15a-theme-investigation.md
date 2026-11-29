SIZE_GUARD_MAX: 400
# Step 15a: Why does 3.2's story window look white when 3.0.166's is dark navy?  (INVESTIGATION, deliverable is a findings document)   [spec v1, owner-approved framing]
## Problem
The owner runs two builds: release 3.0.166 (git tag `3.0.166`) and this branch (3.2). In 3.0.166 the story (main text) window has a dark navy background; in 3.2 it is white. The owner does not specifically want "Tokyo Night": they want to know WHY the two differ and then pick "a nice middle ground", a good dark-ish default that comes from understanding what 166 did. Issue #15 (`docs/issues/15-tokyo-night-theme.md`) holds the original theme ideas; this ticket replaces its investigation step.
## Deliverable
ONE new file, `docs/issues/15a-findings.md`. No production code, no resource, no test and no build file changes. Every claim in it cites `path:line` (and the ref it was read at, either `3.0.166` or HEAD).
## Questions the findings must answer (in this order)
1. **166's source of the navy.** Read the 166 sources with `git show 3.0.166:<path>` (the tag exists in this clone; if `git show 3.0.166:...` fails, say so at the top of the findings and stop, do not guess). Find exactly where the story window's background and text colors were decided in 166: the Material theme (`compose/.../ui/theme/Color.kt`, `Theme.kt`), the old `skin.json`, preset handling, window settings defaults, colors sent by the game itself (Wrayth `<preset>`/window settings in `wrayth/`), per-window styles. Name the single mechanism (or the order of mechanisms) that yields the navy, and give the actual hex value(s).
2. **3.2's source of the white.** Same question for HEAD: the preset layering in `SkinPresets.kt` and `WindowRegistryImpl.kt` (around line 431, `SAFE_DEFAULT_STYLE` sits under the skin), the `default` preset in `compose/skin/skin.json` (light `#FFFFFF`, dark `#1E1F22` at last look), `ThemeSetting` AUTO following the OS, and anything the game or the user's saved settings can override. State which layer wins in each combination (OS light/dark x game-sent colors present/absent).
3. **Difference table.** A markdown table of every default color that differs between 166 and HEAD for: story window background and text; command input; the other text windows; panel/progress-bar backgrounds; window chrome/title bar; scrollbar. Columns: element, 166 value + source, HEAD value + source (both light and dark where HEAD has both).
4. **Why the owner sees white.** Using only what the code shows, say which condition makes 3.2 pick the light slots (for example `ThemeSetting.AUTO` with the OS in light mode) and what the owner would see if the theme were forced to DARK.
5. **Recommendation.** A short proposal of "middle ground" default values (hex) for the `default` preset and the other differing elements, justified by the table (for example: keep 3.2's structure but make the dark slot the navy family that 166 used, and make AUTO's light slot unchanged). Say precisely which files and keys a follow-up change (15b, NOT part of this ticket) would edit, and how many lines it would be. Do not make that change.
## Acceptance criteria
- Only `docs/issues/15a-findings.md` is added; `git diff --name-only` shows nothing else; `git diff --check` clean.
- Every `path:line` the document cites exists and says what the document claims (the reviewer spot-checks at least ten, mixing both refs).
- `./gradlew :desktopApp:compileKotlin ktlintCheck -PiosSkip=true --console=plain` still passes (nothing else changed).
## Explicit boundaries
- Read-only research. Do not edit anything except the one new file.
- Stay in your worktree on your own branch; never run `ssh`, `scp`, `systemctl`, `git push`, or live-character commands. Never start background jobs. Commit the findings file on the branch.
- Report uncertainty honestly: mark any statement you could not verify in the sources as UNVERIFIED instead of guessing.
