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
