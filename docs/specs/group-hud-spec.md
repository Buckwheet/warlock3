# Group HUD — Compact Command & Control Window (Research & Design Spec)

**Branch:** `feat/group-hud`  
**Status:** Research / Design Proposal

---

## 1. Problem
Mirroring 6 full `UberBar` windows side-by-side works, but doesn't scale visually or ergonomically:
- **~40% of the width is 6 full injury dolls**, even when every character is completely uninjured.
- **Repeated boilerplate labels** (`Today:`, `AVG/Hr:`, `Pulse:`, `Room:`, `Silver:`, `Bounty:`, `Favor`, `until next ATP`, `until TP`) appear 6 times across 6 separate dockable windows.
- **No cross-character awareness** — spotting that one character drifted to a different room or took a rank-2 wound requires scanning 6 separate panels.
- **6 separate dockable windows** mean 6 title bars, 6 dock leaves, and 6x the Compose layout/render work.

---

## 2. What Warlock 3 Already Provides (Zero-Copy Foundation)
The multi-tab plumbing is already in place:
- **`PanelSource`** (`compose/src/commonMain/kotlin/warlockfe/warlock3/compose/ui/game/PanelSource.kt`): every connected tab exposes `characterName: StateFlow<String?>` and `panelObjects(id: String): StateFlow<List<PanelObject>>`.
- **`GroupLeader.kt`** (`desktopApp/src/main/kotlin/warlockfe/warlock3/app/GroupLeader.kt`): `defaultPanelSource(game)` and `SiblingPanels` already project live `StateFlow<List<PanelObject>>` without copying panel contents.
- **`PanelObject`** (`core/src/commonMain/kotlin/warlockfe/warlock3/core/client/PanelObject.kt`): UberBar and built-in panels (`minivitals`, `injuries`, `stance`, `encum`) are already parsed into typed `PanelObject.ProgressBar(id, value, text)`, `PanelObject.Label(id, value)`, `PanelObject.Image(id, name)`, etc.
- **`TabbedWindowState.kt`**: already tracks `tabs`, `activeTab`, `leaderTab`, `selectTab(tab)`, and `CommandBroadcast` (`/<name>`, `/!<name>`, `/all`).

**Memory impact:** Replacing 6 mirrored UberBar dock windows with **1** `"group-hud"` dock window actually **reduces** memory and Compose node count (1 dock leaf, 1 title bar, no 6x injury-doll bitmaps when healthy, zero extra network or stream allocations).

---

## 3. Proposed UX: Single `"Group HUD"` Window

### Layout
One dockable window (`"group-hud"`) displaying **1 compact row per connected character** in tab order (including the leader, marked with a subtle crown/star icon):

```text
┌─ Group HUD ────────────────────────────────────────────────────────── [⚙] [×] ─┐
│ Name      │ HP        │ Mana      │ Stam      │ Spir  │ Mind      │ Rm    │ Inj │
├───────────┼───────────┼───────────┼───────────┼───────┼───────────┼───────┼─────┤
│ ★ Prisym  │ ████ 252  │ ████ 359  │ ████ 143  │ 11/11 │ must rest │ 29881 │  ●  │
│   Jinsem  │ ████ 283  │ ████ 354  │ ████ 194  │ 10/10 │ must rest │ 29881 │  ●  │
│   Avrian  │ ████ 180  │ ███░ 492  │ ████ 137  │ 10/10 │ numbed    │ 29881 │  ●  │
│   Susurro │ ████ 180  │ ███░ 494  │ ████ 137  │ 12/12 │ numbed    │ 29881 │  ●  │
│   Erollus │ ████ 228  │ ████ 402  │ ████ 123  │ 10/10 │ must rest │ 29881 │  ●  │
│   Amn     │ ████ 227  │ ████ 321  │ ████ 145  │ 10/10 │ numbed    │ 29881 │  ●  │
└────────────────────────────────────────────────────────────────────────────────┘
```
6 characters fit in **~180–210px height** instead of taking an entire monitor-wide band.

### Toggleable Columns / Fields (via `[⚙]` menu in the HUD header)
**Design principle:** Start with **everything UberBar offers ON by default** so nothing is missing on first open, and let the user toggle off any column/row they don't want (persisted in client settings):

| Column / Field | Default | Source (`PanelObject` / `GameViewModel`) | Smart Behavior |
|---|---|---|---|
| **Name** | Always ON | `PanelSource.characterName` | Click row to switch to that tab; highlight active tab & leader. |
| **Vitals (HP / Mana / Stam / Spir)** | **ON** | `UberBar` / `minivitals` `ProgressBar`s | Compact colored bars with `cur/max` or `cur`; flash/tint when low (<35%). |
| **Mind** | **ON** | `UberBar` mind `ProgressBar` | Compact bar + label (`clear`, `numbed`, `must rest`, `saturated`). |
| **Room #** | **ON** | `UberBar` `Room:` label | **Highlights amber/red** if a character's room != leader's room ("left behind" alert). |
| **Injuries** | **ON** | `UberBar` / `injuries` `Image` objects | Green `●` when healthy; shows compact badges (`Head 2`, `RArm 1`, `Bleed`) **only** when injured. |
| **XP Stats** (`Today`, `AVG/Hr`, `Pulse`, `TP`, `ATP`) | **ON** | `UberBar` labels & bars | All UberBar XP metrics visible by default; individually toggleable off. |
| **Economy / Misc** (`Silver`, `Bounty`, `Favor`) | **ON** | `UberBar` labels | All UberBar economy/favor metrics visible by default; individually toggleable off. |
| **RT / CT** | OFF (extra) | `GameViewModel.roundTime` / `castTime` | Optional non-UberBar countdown pill (`3s`) only when > 0. |
| **Stance / Encum** | OFF (extra) | `stance` / `encum` panels | Optional non-UberBar compact `O/A/F/N/G/D` + `%`. |

### Command & Control Interactions
- **Left-click a row:** switches `GameWindowGroup.activeTab` to that character's tab.
- **Right-click a row:** quick menu — *Switch to tab*, *Set as leader*, *Send command (`/<name> ...`)* (prefills `/<name> ` in the command input bar!).
- **Coexistence with UberBar mirrors:** Users can choose in the Group menu between *Group HUD (compact)*, *Individual UberBar mirrors*, or *Off* — nothing existing is broken.

---

## 4. Technical Design & Data Extraction

1. **Pure Data Model (`compose/commonMain`):**
   - `GroupHudColumn` enum (`HP`, `MANA`, `STAMINA`, `SPIRIT`, `MIND`, `ROOM`, `INJURIES`, `RT_CT`, `XP_STATS`, `ECONOMY`) + `Set<GroupHudColumn>` persisted in `ClientSettings`.
   - `GroupHudMember` immutable data class holding parsed vitals (`VitalBar(percent, label)`), `mind`, `roomId`, `injuries: List<InjuryBadge>`, `todayXp`, `avgHr`, `pulse`, `silver`, `bounty`, `favor`, `atp`, `tp`, `isLeader`, `isActive`.
   - Pure function `extractGroupHudMember(name: String, uberBar: List<PanelObject>, miniVitals: List<PanelObject> = emptyList()): GroupHudMember` — maps `PanelObject.ProgressBar` / `Label` / `Image` IDs cleanly with zero UI dependency (100% unit-testable in `commonTest`).
2. **Composable (`compose/commonMain`):**
   - `GroupHudView(members: List<GroupHudMember>, visibleColumns: Set<GroupHudColumn>, onToggleColumn: (GroupHudColumn) -> Unit, onSelectMember: (String) -> Unit, onPrefillCommand: (String) -> Unit)`.
   - Uses `remember` + per-row `key(member.id)` so a pulse update on 1 character only recomposes that 1 row.
3. **Desktop Wiring (`desktopApp`):**
   - Expose a single `"group-hud"` dockable window on `GameWindowGroup` / `DesktopDockHost` fed by `tabs.mapNotNull { defaultPanelSource(it) }`.

---

## 5. Suggested Implementation Slices (for the M1 Loop)
1. **Slice 1 — Data model & `PanelObject` extractor (~80–120 prod lines):** `GroupHudMember`, `GroupHudColumn`, `extractGroupHudMember(...)`, plus unit tests covering healthy vs. injured dolls, room mismatch detection, and missing/partial UberBar panels.
2. **Slice 2 — `GroupHudView` composable & column toggles (~150–200 prod lines):** Compact table UI, low-vital tinting, room-mismatch highlight, injury badges, and `[⚙]` column-toggle menu persisted in `ClientSettings`.
3. **Slice 3 — `GameWindowGroup` / `DesktopDockHost` wiring (~80–120 prod lines):** Register `"group-hud"` as a single dockable window, click-to-switch-tab, right-click prefill `/<name> `, and Group menu toggle (*Group HUD* vs *UberBar Mirrors*).
