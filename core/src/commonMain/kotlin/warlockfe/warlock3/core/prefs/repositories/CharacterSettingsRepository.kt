package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.prefs.config.applyBaseStyle
import warlockfe.warlock3.core.prefs.config.toBaseStyleLayer
import warlockfe.warlock3.core.prefs.dao.CharacterSettingDao
import warlockfe.warlock3.core.prefs.models.CharacterSettingEntity
import warlockfe.warlock3.core.prefs.persistToDatabase
import warlockfe.warlock3.core.prefs.persistToDatabaseOutcome
import warlockfe.warlock3.core.prefs.persistToDatabaseResult
import warlockfe.warlock3.core.text.FontConfig
import warlockfe.warlock3.core.text.StyleLayer

const val DEFAULT_MAX_TYPE_AHEAD = 0
const val MAX_TYPE_AHEAD_KEY = "typeahead"
const val SCRIPT_COMMAND_PREFIX_KEY = "script_command_prefix"
private const val MAIN_WINDOW_X_KEY = "mainWindowX"
private const val MAIN_WINDOW_Y_KEY = "mainWindowY"
private const val MAIN_WINDOW_WIDTH_KEY = "mainWindowWidth"
private const val MAIN_WINDOW_HEIGHT_KEY = "mainWindowHeight"
private const val MAIN_WINDOW_MAXIMIZED_KEY = "mainWindowMaximized"

/**
 * A character's main-window bounds. [x] and [y] are null, both together, when the window's position
 * was unknown (Wayland never tells a client where its window is), and a save then keeps the
 * position saved before.
 */
data class MainWindowBounds(
    val x: Int?,
    val y: Int?,
    val width: Int,
    val height: Int,
)

/**
 * The outcome of a conditional save: [Applied] means storage took the value, [Conflicted] means it still held a different one and was left
 * alone (also a completed write, but not this one), and [Failed] means storage could not be reached, so the value is still owed.
 */
enum class ConditionalWriteResult { Applied, Conflicted, Failed }

/**
 * Per-character settings. The two user-editable scalars ([MAX_TYPE_AHEAD_KEY],
 * [SCRIPT_COMMAND_PREFIX_KEY]) live in the character's TOML config via [CharacterConfigStore]; the
 * generic key/value API routes everything else (main-window bounds, pane splits, ...) to SQLite,
 * since that's auto-saved geometry that churns on every resize.
 */
class CharacterSettingsRepository(
    private val characterSettingsQueries: CharacterSettingDao,
    private val store: CharacterConfigStore,
    private val settingsProblems: SettingsProblems,
) {
    suspend fun save(
        characterId: String,
        key: String,
        value: String,
    ) {
        when (key) {
            MAX_TYPE_AHEAD_KEY -> {
                store.mutate(characterId) { it.copy(settings = it.settings.copy(typeahead = value.toIntOrNull())) }
            }

            SCRIPT_COMMAND_PREFIX_KEY -> {
                store.mutate(characterId) { it.copy(settings = it.settings.copy(scriptCommandPrefix = value)) }
            }

            else -> {
                persistToDatabase(settingsProblems, "this character's settings") {
                    characterSettingsQueries.save(
                        CharacterSettingEntity(characterId = characterId, key = key, value = value),
                    )
                }
            }
        }
    }

    /**
     * [save], reporting whether the value reached storage. A caller that keeps the value until it is stored (the debounced auto-saves)
     * needs to know, or a failed write is mistaken for a committed one and never retried.
     */
    suspend fun saveResult(
        characterId: String,
        key: String,
        value: String,
    ): Boolean =
        when (key) {
            MAX_TYPE_AHEAD_KEY, SCRIPT_COMMAND_PREFIX_KEY -> {
                save(characterId, key, value)
                true
            }

            else -> {
                persistToDatabaseResult(settingsProblems, "this character's settings") {
                    characterSettingsQueries.save(
                        CharacterSettingEntity(characterId = characterId, key = key, value = value),
                    )
                }
            }
        }

    /**
     * Stores [value] only when the character has no value for [key] yet. Two sessions that both started without a saved record can
     * otherwise stack their initial defaults over whatever the other has since saved; true also when an existing value was kept, which is a
     * successful no-op.
     */
    suspend fun saveIfAbsent(
        characterId: String,
        key: String,
        value: String,
    ): Boolean = saveIfMatches(characterId, key, null, value) != ConditionalWriteResult.Failed

    /**
     * Stores [value] only while the character's value for [key] still equals [expected] (`null`: there is no record), so an automatic write
     * cannot replace what another session has stored since. [ConditionalWriteResult.Conflicted] says the record differs and was left alone;
     * [ConditionalWriteResult.Failed] says storage could not be reached and the write is still owed.
     */
    suspend fun saveIfMatches(
        characterId: String,
        key: String,
        expected: String?,
        value: String,
    ): ConditionalWriteResult =
        when (key) {
            MAX_TYPE_AHEAD_KEY, SCRIPT_COMMAND_PREFIX_KEY -> {
                // The TOML settings have no conditional write: compare the current value first,
                // then save, which is as close as their read-modify-write store gets.
                if (get(characterId, key) != expected) {
                    ConditionalWriteResult.Conflicted
                } else {
                    save(characterId, key, value)
                    ConditionalWriteResult.Applied
                }
            }

            else -> {
                persistToDatabaseOutcome(settingsProblems, "this character's settings", ConditionalWriteResult.Failed) {
                    val applied =
                        if (expected == null) {
                            characterSettingsQueries.insertIfAbsent(
                                CharacterSettingEntity(characterId = characterId, key = key, value = value),
                            ) != -1L
                        } else {
                            characterSettingsQueries.updateIfMatches(characterId, key, expected, value) > 0
                        }
                    if (applied) ConditionalWriteResult.Applied else ConditionalWriteResult.Conflicted
                }
            }
        }

    suspend fun get(
        characterId: String,
        key: String,
    ): String? =
        when (key) {
            MAX_TYPE_AHEAD_KEY -> {
                store
                    .current(characterId)
                    .settings.typeahead
                    ?.toString()
            }

            SCRIPT_COMMAND_PREFIX_KEY -> {
                store.current(characterId).settings.scriptCommandPrefix
            }

            else -> {
                characterSettingsQueries.getByKey(characterId = characterId, key = key)
            }
        }

    fun observe(
        characterId: String,
        key: String,
    ): Flow<String?> =
        when (key) {
            MAX_TYPE_AHEAD_KEY -> store.observe(characterId).map { it.settings.typeahead?.toString() }
            SCRIPT_COMMAND_PREFIX_KEY -> store.observe(characterId).map { it.settings.scriptCommandPrefix }
            else -> characterSettingsQueries.observeByKey(characterId = characterId, key = key)
        }

    // --- Default fonts: the character's TOML settings ---

    /** The font used for monospace-flagged text (ASCII maps, tables, etc.). Null until the user picks one. */
    fun observeMonoFont(characterId: String): Flow<FontConfig?> = store.observe(characterId).map { it.settings.monoFont }

    /** The font used for widgets in panel windows. Null until the user picks one. */
    fun observePanelFont(characterId: String): Flow<FontConfig?> = store.observe(characterId).map { it.settings.panelFont }

    /**
     * The multiplier applied to the pixel-sized widget geometry in panel windows. Null until the user
     * picks one; it never scales the font, nor widgets the game sized as a percentage of the panel.
     */
    fun observePanelScale(characterId: String): Flow<Float?> = store.observe(characterId).map { it.settings.panelScale }

    suspend fun saveMonoFont(
        characterId: String,
        font: FontConfig?,
    ) {
        store.mutate(characterId) { it.copy(settings = it.settings.copy(monoFont = font?.takeUnless { f -> f.isEmpty() })) }
    }

    suspend fun savePanelFont(
        characterId: String,
        font: FontConfig?,
    ) {
        store.mutate(characterId) { it.copy(settings = it.settings.copy(panelFont = font?.takeUnless { f -> f.isEmpty() })) }
    }

    suspend fun savePanelScale(
        characterId: String,
        scale: Float?,
    ) {
        store.mutate(characterId) { it.copy(settings = it.settings.copy(panelScale = scale)) }
    }

    /**
     * The character's (or global scope's) base text style — the colors + font + italic/underline that
     * un-styled game text renders as (the former "default" preset). Assembled from the settings config;
     * editing works on the whole layer so writing back preserves the font when only a color changed.
     */
    fun observeBaseStyle(characterId: String): Flow<StyleLayer> = store.observe(characterId).map { it.settings.toBaseStyleLayer() }

    suspend fun saveBaseStyle(
        characterId: String,
        layer: StyleLayer,
    ) {
        store.mutate(characterId) { it.copy(settings = it.settings.applyBaseStyle(layer)) }
    }

    suspend fun saveMainWindowBounds(
        characterId: String,
        bounds: MainWindowBounds,
    ) {
        if (bounds.x != null && bounds.y != null) {
            save(characterId, MAIN_WINDOW_X_KEY, bounds.x.toString())
            save(characterId, MAIN_WINDOW_Y_KEY, bounds.y.toString())
        }
        save(characterId, MAIN_WINDOW_WIDTH_KEY, bounds.width.toString())
        save(characterId, MAIN_WINDOW_HEIGHT_KEY, bounds.height.toString())
    }

    /** Whether the character's main window was last left maximized; its bounds are the unmaximized ones. */
    suspend fun getMainWindowMaximized(characterId: String): Boolean = get(characterId, MAIN_WINDOW_MAXIMIZED_KEY)?.toBoolean() ?: false

    suspend fun saveMainWindowMaximized(
        characterId: String,
        maximized: Boolean,
    ) {
        save(characterId, MAIN_WINDOW_MAXIMIZED_KEY, maximized.toString())
    }

    suspend fun getMainWindowBounds(characterId: String): MainWindowBounds? {
        val x = get(characterId, MAIN_WINDOW_X_KEY)?.toIntOrNull()
        val y = get(characterId, MAIN_WINDOW_Y_KEY)?.toIntOrNull()
        val width = get(characterId, MAIN_WINDOW_WIDTH_KEY)?.toIntOrNull() ?: return null
        val height = get(characterId, MAIN_WINDOW_HEIGHT_KEY)?.toIntOrNull() ?: return null

        return MainWindowBounds(
            x = x?.takeIf { y != null },
            y = y?.takeIf { x != null },
            width = width,
            height = height,
        )
    }
}
