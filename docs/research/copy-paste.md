# Research: copy/paste hot keys and right-click in the tabbed build

Status: research pass, no production code changed. File:line citations are from this commit.

## Q1 Hot keys

Default macros (`InitializeDefaultMacros.kt:52-55`): `{Copy}`, `{Paste}`, `{Cut}`, `{SelectAll}` all
on `Key.C/V/X/A` with `ctrl = true`, `sinceVersion = 4`. `MACRO_DEFAULTS_VERSION = 4`
(`InitializeDefaultMacros.kt:10`). Comment at `:49-51`: macros were removed once, restored after
`SelectionContainer` gained a usable state. Migration: `seedAndMigrateDefaultMacros`
(`InitializeDefaultMacros.kt:74-80`) adds defaults with `sinceVersion > baseline`, baseline =
`clientSettings.getMacroDefaultsVersion() ?: 0`, then records version 4. Doc comment at `:65-73`
says only unbound key combos are added (`addMissingGlobalMacros` itself not read — see Deferred).

Premise check: at this commit the hot-key macros exist in the tree, so "not released" is false for
hot keys here.

Path: `GameKeyHandler` (`compose/.../ui/game/GameKeyHandler.kt:31-52`) — the find bar steps aside
(`:38`); otherwise `viewModel.handleKeyPress(event)` runs first; if it returns false on KeyDown with
no alt/ctrl/meta, focus moves to the entry (`:43-50`). Then `MacroRunner.kt:83-103`: exact lookup
`macros.value[event.toKeyCombo()]`; a match returns true and consumes the key; Enter is the only
fallback (`:105-108`). Then `MacroCommands.kt:33-47` maps `copy`/`paste`/`cut`/`selectall`.

`GameViewModel.kt:612` (`windowSelectionController`, one per VM). `:628-645` `copySelection`: entry
selection first when `entryFocused`, else `selectionFor(selectedWindow)`, joined with newline.
`:647-657` `selectAll`: entry if focused, else the window's `selectAll()` (composed rows only).
`:659-664` `entryFocused` and `setEntryFocused`. `:666-677` `cutEntrySelection` returns early unless
the entry is focused (`:670`). `:679-689` `pasteIntoEntry` always targets the entry.

Entry focus source: `DesktopWarlockEntry.kt:90` (`onFocusChange = viewModel::setEntryFocused`) and
`:159` (`.onFocusChanged`). No reset on disposal was seen in `:150-190`.

Story window registration: `WindowViewScaffold.kt:325-339` (`DisposableEffect` registering
`WindowSelection` with `selectedTexts` and `selectAll`), `:340-343` (`SelectionContainer(state,
pinSelectionRows)`).

| case | path | result |
|---|---|---|
| (a) entry focused with a selection | key -> `GameKeyHandler` -> `MacroRunner` -> `copy` -> `copySelection` (`GameViewModel.kt:634-640`) | works (code reading): entry selection copied to clipboard |
| (b) story window drag selection | key -> `GameKeyHandler` -> `MacroRunner` -> `copy` -> `copySelection` (`:641-645`) | works (code reading): `selectionFor(selectedWindow)?.selectedTexts`, joined with newline |
| (c) docked non-story window | same path, but no `SelectionContainer`/`WindowSelection` exists for it | no-op: `selectionFor` returns nothing, nothing copied |
| (d) after a tab switch | same path; stale `entryFocused` risk | UNVERIFIED / candidate failure |

(d): `DesktopWarlockEntry.kt:159` sets `entryFocused` on focus change, but nothing clears it when the
entry is removed while focused. A stale `true` on a tab's VM would make Ctrl+C copy the entry
selection instead of the window selection. **UNVERIFIED** — needs the experiment below.

## Q2 Right click

Entry menu: `DesktopWarlockEntry.kt:161-167` appends only "Settings". Built-in menu items are NOT
determined from the repo (no Compose 1.13 sources jar; only the binary
`foundation-desktop-1.13.0-rc01.jar` in the Gradle cache). **UNVERIFIED**: whether Copy/Select all
appear in the built-in menu.

Story window menu: `WindowViewScaffold.kt:150-157` applies `addTextContextMenuOptions` to
`WindowViewContent`; `:564-586` appends only "Window settings ...", "Clear window", and "Hide window"
(if `canHide`). **No Copy or Select all anywhere in repo code.** Built-in menu items NOT determined
(UNVERIFIED).

Experiment: run `./gradlew :desktopApp:run`, select text in a story window, right-click, and
screenshot; also check whether right-click clears the selection first.

## Q3 Upstream

`gh pr view 304 --repo sproctor/warlock3`: MERGED (sproctor). The crash fix plus the copy/paste/cut/
select-all restoration (`364b4fdb` removal). `{copy}` = the focused window's selection joined with
newlines, byte-identical to Ctrl+C in the window; `{selectall}` = the focused window, as much as is
composed (all Compose offers inside a lazy list); `{paste}` = the command entry; `{cut}` = the entry
only, and nothing unless it has focus — cutting from a window would mean deleting the game's own
text. Also notes: the macros shadow the entry's native keys (`handleKeyPress` returns true on a match,
so nothing else acts on Ctrl+C/Ctrl+A); `WraythImporter` now imports `{command}` macros for these;
phone tab-switch shared `SelectionState` bug fixed by keying state on the window name; `SafeClipboard`
work is in PR 307.

`gh pr view 307 --repo sproctor/warlock3`: MERGED (sproctor). "Keep a busy system clipboard from
crashing the desktop app" — `SafeClipboard` decorates the platform clipboard (retry 4x/50 ms, then
drop), provided per scene; `SelectionContainer`/text fields otherwise could throw `IllegalStateException`
on a busy clipboard.

`gh issue list --repo sproctor/warlock3 --search "copy paste clipboard selection"`: no hits.
`gh pr list --repo sproctor/warlock3 --search "clipboard context menu"`: no hits.

Known limits cited in the code: composed rows only (`GameViewModel.kt:654-655`); selection cleared on
trim (`WindowViewScaffold`/selection trim path — see PR 304); native key shadowing
(`GameViewModel.kt:629-632`); untested focus routing (PR 304 notes `GameViewModel` takes sixteen
repositories, so focus routing in `{copy}`/`{selectall}` has no unit test).

## Q4 macOS

Defaults use `ctrl = true` only (`InitializeDefaultMacros.kt:52-55`). `MacroKeyCombo` has a `meta`
field (`core/src/commonMain/kotlin/warlockfe/warlock3/core/macro/MacroKeyCombo.kt:8`). A macOS build
would need Meta variants. Note only — not implemented.

## Deferred

Searched but not read / not determined:
- `addMissingGlobalMacros` implementation (referenced at `InitializeDefaultMacros.kt:77`).
- Importer keys question: `MacroRepository.kt:89` (`importMacros`), `ExportRepository.kt:317`
  (`importFull`), `:363` (`importCharacter`), `core/.../prefs/export/MacroExport.kt`. Only signatures
  read; whether keys survive an import is NOT determined.
- Built-in Compose 1.13 SelectionContainer menu contents: only the binary jar exists, no sources.
- Entry focus disposal behaviour: nothing seen in `DesktopWarlockEntry.kt:150-190`; stale
  `entryFocused` on disposal UNVERIFIED.

Product question (owner decision needed): should Cut work in story windows? It is a no-op by design
(`GameViewModel.kt:670`) because game text is read-only.
