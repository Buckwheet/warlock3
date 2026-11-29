# Issue #14: Group Leader Tab — Multi-Character Uberbars View

> **Status: 14a DONE (`587228a6`, merged on `feat/v3.2.0-beta.3-memopt`); 14b = STUB — Not Started**
> Do **not** implement from this stub directly. When ready to build:
> 1. Resolve the Open Design Decisions below with the user.
> 2. Split into small slices and run through **Haiku 5.5** (`SCOPE_REVIEW=1`) + `run-warlock3.sh` (`AGY_ENABLE=1`, `AGY_AFTER=3`).

---

## Problem / User Request
When multiple characters (e.g., **Karkith** and **Amn**) are logged in as tabs inside a single `GameWindowGroup` window, switching tabs is inconvenient when boxing/leading a group. The user wants a **"Group Leader"** tab where the leader's screen shows **both the leader's own uberbar and sibling tabs' live uberbars** (for example, Karkith's and Amn's uberbars together on the leader tab) in real time without having to switch away from the leader tab.

---

## Verified Codebase Anchors
- `desktopApp/src/main/kotlin/warlockfe/warlock3/app/TabbedWindowState.kt`
  - `GameWindowGroup` owns `tabs`, `activeTab`, per-tab `ViewModelStoreOwner`, and per-tab `DesktopDockHost`.
- `desktopApp/src/main/kotlin/warlockfe/warlock3/app/TabbedContent.kt`
  - `TabbedContent` composes only `activeTab` while sibling tabs in `group.tabs` keep their connections, view models, and state flows alive in the background.
- `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/ui/window/WindowRegistryImpl.kt`
  - Owns per-character `panels: AtomicReference<PersistentMap<String, ComposePanelState>>`.
- `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/ui/window/ComposePanelState.kt`
  - Exposes `val objects: StateFlow<List<PanelObject>>`, which keeps updating as `<dialogData>` updates arrive for background tabs.
- `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/ui/window/WindowUiState.kt` (`PanelWindowData`), plus Compose panel renderers under `compose/src/commonMain/kotlin/warlockfe/warlock3/compose/ui/window/` (`PanelObjectLayout.kt`, `PanelProgressBar.kt`, `PanelWidgets.kt`, `WindowView.kt`).

---

## Open Design Decisions (Confirm Before Slicing / Implementation)
1. **Target panel IDs to mirror:** Mirror only standard Warlock/Wrayth uberbar/vital panel IDs (e.g., `uberbar`, `uberbarv_d`, `minivitals`) or allow configurable panel IDs?
2. **Container & placement on the leader tab:** Dedicated dockable pane (e.g., **"Group Uberbars"**) vs a pinned strip/overlay inside `GameView`, showing each character's name header (and click-header-to-switch-tab)?
3. **Leader selection UX:** Explicit **"Set as Group Leader"** toggle on a tab (persisting across tab switches cleanly) vs simply enabling a **"Show Group Uberbars"** pane on whichever tab is active?
4. **Command / click routing:** Clicking a clickable widget/button inside a mirrored sibling uberbar must dispatch the command to **that sibling character's** `GameClient` / command sender — never the leader's.
5. **Memory & lifecycle constraint:**
   - Observe **only** each sibling tab's `ComposePanelState.objects` flow (plus character display name / skin) — **do not** compose full sibling `GameView`s or subscribe to sibling text streams.
   - Cleanly drop observers when a sibling tab disconnects, logs out, or is closed (`closing == true`), or when multiple characters share identical panel object definitions.

---

## Proposed Future Slicing (Subject to Haiku 5.5 `SCOPE_REVIEW=1`)
- **Slice `#14a` — Group Leader State & Sibling Panel Observation (`<= 300` prod lines + unit tests):**
  - Track optional group-leader tab identity / sibling panel projection in `GameWindowGroup` (or a small helper bridged to `desktopApp` / `compose`).
  - Expose live `(tab, characterName, panelState)` entries for sibling `ConnectedGameState` tabs without mounting sibling UI trees.
  - Unit tests covering tab add/remove/close, background disconnect cleanup, and zero stale references after close.
- **Slice `#14b` — Group Uberbars Pane, Leader Toggle & Command Routing (`<= 350` prod lines + Compose tests):**
  - UI pane rendering leader + sibling uberbars side-by-side or stacked using existing panel object renderers (`PanelObjectLayout` / `PanelProgressBar` / `PanelWidgets`).
  - Leader toggle in tab menu / UI and command routing targeting each sibling tab's own client.
  - Compose UI tests covering two tabbed characters updating live and command dispatch going to the clicked character.
