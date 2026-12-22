package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import warlockfe.warlock3.core.prefs.CompassStyle
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.prefs.ReleaseChannelSetting
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.ThemeSetting
import warlockfe.warlock3.core.prefs.config.ClientConfig
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.dao.ClientSettingDao
import warlockfe.warlock3.core.prefs.deploymentOriginOrNull
import warlockfe.warlock3.core.prefs.models.ClientSettingEntity
import warlockfe.warlock3.core.prefs.persistToDatabase
import warlockfe.warlock3.core.prefs.validateLichVmSettings
import warlockfe.warlock3.core.util.LogSettings
import warlockfe.warlock3.core.util.LogType
import warlockfe.warlock3.core.util.WarlockDirs

/**
 * Client-wide settings. The user-editable application settings (theme, scrollback, link/image
 * toggles, logging, skin, release channel) live in `client.toml` via [ClientConfigStore]; the
 * machine-managed bits, the main window's last size ([getWidth]/[getHeight]), the last logged-in
 * username, and the update-skip flag, stay in SQLite where high-churn geometry belongs.
 */
class ClientSettingRepository(
    private val clientSettingDao: ClientSettingDao,
    private val clientConfigStore: ClientConfigStore,
    private val warlockDirs: WarlockDirs,
    private val settingsProblems: SettingsProblems,
) {
    // --- Machine state / geometry: SQLite ---

    suspend fun getWidth(): Int? = getInt("width")

    suspend fun getHeight(): Int? = getInt("height")

    /** Whether the main window was last left maximized. */
    suspend fun getMaximized(): Boolean = getBoolean("maximized") ?: false

    suspend fun getIgnoreUpdates(): Boolean = getBoolean("ignoreUpdates") ?: false

    fun observeIgnoreUpdates(): Flow<Boolean> = observe("ignoreUpdates").map { it?.toBoolean() ?: false }

    suspend fun getLastUsername(): String? = get("lastUsername")

    /** The id of the most recently launched connection, used for auto-connect-on-startup. */
    suspend fun getLastConnectionId(): String? = get("lastConnectionId")

    suspend fun putLastConnectionId(value: String?) {
        put("lastConnectionId", value)
    }

    suspend fun putWidth(value: Int) {
        putInt("width", value)
    }

    suspend fun putHeight(value: Int) {
        putInt("height", value)
    }

    suspend fun putMaximized(value: Boolean) {
        putBoolean("maximized", value)
    }

    suspend fun putLastUsername(value: String?) {
        put("lastUsername", value)
    }

    suspend fun putIgnoreUpdates(value: Boolean) {
        putBoolean("ignoreUpdates", value)
    }

    /** Whether the user declined the AppImage "add to your applications" offer; never re-ask. */
    suspend fun getIgnoreAppImageIntegration(): Boolean = getBoolean("ignoreAppImageIntegration") ?: false

    suspend fun putIgnoreAppImageIntegration(value: Boolean) {
        putBoolean("ignoreAppImageIntegration", value)
    }

    // --- User-editable application settings: client.toml ---

    fun observeTheme(): Flow<ThemeSetting> =
        clientConfigStore.observeClient().map { config ->
            config.theme?.let { runCatching { ThemeSetting.valueOf(it) }.getOrNull() } ?: ThemeSetting.AUTO
        }

    fun observeCompassStyle(): Flow<CompassStyle> =
        clientConfigStore.observeClient().map { config ->
            config.compassStyle?.let { runCatching { CompassStyle.valueOf(it) }.getOrNull() } ?: CompassStyle.BUTTONS
        }

    suspend fun getReleaseChannel(): ReleaseChannelSetting =
        clientConfigStore
            .currentClient()
            .releaseChannel
            ?.let { value -> ReleaseChannelSetting.entries.firstOrNull { it.name == value } }
            ?: ReleaseChannelSetting.CURRENT

    fun observeReleaseChannel(): Flow<ReleaseChannelSetting> =
        clientConfigStore.observeClient().map { config ->
            config.releaseChannel?.let { value -> ReleaseChannelSetting.entries.firstOrNull { it.name == value } }
                ?: ReleaseChannelSetting.CURRENT
        }

    fun observeSkinFile(): Flow<String?> = clientConfigStore.observeClient().map { it.skinFile }

    fun observeLogSettings(): Flow<LogSettings> = clientConfigStore.observeClient().map { it.toLogSettings() }

    /** The settings as they stand right now, for callers that can't wait for the flow to emit. */
    fun getLogSettings(): LogSettings = clientConfigStore.currentClient().toLogSettings()

    private fun ClientConfig.toLogSettings(): LogSettings =
        LogSettings(
            basePath = logPath ?: warlockDirs.logDir,
            type = logType?.let { runCatching { LogType.valueOf(it) }.getOrNull() } ?: LogType.SIMPLE,
            logTimestamps = logTimestamps,
        )

    fun observeMaxScrollLines(): Flow<Int> = clientConfigStore.observeClient().map { it.scrollback ?: DEFAULT_MAX_SCROLL_LINES }

    fun observeMinCommandLength(): Flow<Int> = clientConfigStore.observeClient().map { it.minCommandLength ?: DEFAULT_MIN_COMMAND_LENGTH }

    /**
     * Maximum number of commands retained in the command history. Hidden setting: read from
     * `client.toml` only, never written from the UI.
     */
    fun observeHistorySize(): Flow<Int> = clientConfigStore.observeClient().map { it.historySize ?: DEFAULT_HISTORY_SIZE }

    fun observeMarkLinks(): Flow<Boolean> = clientConfigStore.observeClient().map { it.markLinks }

    fun observeAutoConnectLastConnection(): Flow<Boolean> = clientConfigStore.observeClient().map { it.autoConnectLastConnection }

    fun getAutoConnectLastConnection(): Boolean = clientConfigStore.currentClient().autoConnectLastConnection

    suspend fun putAutoConnectLastConnection(value: Boolean) {
        clientConfigStore.mutateClient { it.copy(autoConnectLastConnection = value) }
    }

    /** How far the global default-macro set has been merged in; null on configs written before this existed. */
    suspend fun getMacroDefaultsVersion(): Int? = clientConfigStore.currentClient().macroDefaultsVersion

    suspend fun putMacroDefaultsVersion(value: Int) {
        clientConfigStore.mutateClient { it.copy(macroDefaultsVersion = value) }
    }

    // --- MUD Mobile device token ---

    fun observeMudMobileToken(): Flow<String?> = clientConfigStore.observeClient().map { it.mudMobileToken }

    fun getMudMobileToken(): String? = clientConfigStore.currentClient().mudMobileToken

    suspend fun putMudMobileToken(value: String?) {
        clientConfigStore.mutateClient { it.copy(mudMobileToken = value?.ifBlank { null }) }
    }

    // --- Lich VM control plane ---

    fun getLichVmSettings(): LichVmSettings =
        clientConfigStore.currentClient().let { config ->
            LichVmSettings(
                baseUrl = config.lichVmBaseUrl.orEmpty(),
                controlToken = config.lichVmControlToken.orEmpty(),
                uploadScripts = config.lichVmUploadScripts,
                uploadDatabase = config.lichVmUploadDatabase,
                scriptsDirectoryOverride = config.lichVmScriptsDirectory,
                databasePathOverride = config.lichVmDatabasePath,
                syncBackDb3 = config.lichVmSyncBackDb3,
                lichLogsDir = config.lichVmLogsDirectory.orEmpty(),
            )
        }

    fun getLichVmBaseUrl(): String? = clientConfigStore.currentClient().lichVmBaseUrl

    suspend fun putLichVmBaseUrl(value: String?) {
        clientConfigStore.mutateClient { it.copy(lichVmBaseUrl = value?.trim()?.ifBlank { null }) }
    }

    fun observeLichVmControlToken(): Flow<String?> = clientConfigStore.observeClient().map { it.lichVmControlToken }

    fun getLichVmControlToken(): String? = clientConfigStore.currentClient().lichVmControlToken

    suspend fun putLichVmControlToken(value: String?) {
        clientConfigStore.mutateClient { it.copy(lichVmControlToken = value?.trim()?.ifBlank { null }) }
    }

    /**
     * Validates and stores the URL and token together in one update. Clearing the URL clears its
     * bound token, and an unchanged token from another origin (or with no bound origin) is not
     * carried over: the returned settings then have a blank token until one is entered.
     *
     * When [previousSettings] is provided (the settings loaded into a UI draft), origin changes
     * and token edits are evaluated against that draft's baseline rather than whatever another
     * window may have saved in the meantime.
     */
    suspend fun saveLichVmSettings(
        settings: LichVmSettings,
        previousSettings: LichVmSettings? = null,
    ): Result<LichVmSettings> {
        val target = validateLichVmSettings(settings).getOrElse { return Result.failure(it) }

        var persisted = target
        clientConfigStore.mutateClient { current ->
            val newUrl = target.baseUrl.ifBlank { null }
            val requestedToken = target.controlToken.ifBlank { null }
            val baselineUrl = (previousSettings?.baseUrl ?: current.lichVmBaseUrl)?.trim()?.ifBlank { null }
            val baselineToken = (previousSettings?.controlToken ?: current.lichVmControlToken)?.trim()?.ifBlank { null }
            val baselineOrigin = baselineUrl?.let { deploymentOriginOrNull(it) ?: it.lowercase() }
            val newOrigin = newUrl?.let { deploymentOriginOrNull(it) ?: it.lowercase() }
            val effectiveToken =
                when {
                    newUrl == null || requestedToken == null -> null
                    requestedToken != baselineToken -> requestedToken
                    baselineOrigin != null && baselineOrigin == newOrigin -> requestedToken
                    else -> null
                }
            persisted =
                LichVmSettings(
                    baseUrl = newUrl.orEmpty(),
                    controlToken = effectiveToken.orEmpty(),
                    uploadScripts = target.uploadScripts,
                    uploadDatabase = target.uploadDatabase,
                    scriptsDirectoryOverride = target.scriptsDirectoryOverride,
                    databasePathOverride = target.databasePathOverride,
                    syncBackDb3 = target.syncBackDb3,
                    lichLogsDir = target.lichLogsDir,
                )
            current.copy(
                lichVmBaseUrl = newUrl,
                lichVmControlToken = effectiveToken,
                lichVmUploadScripts = target.uploadScripts,
                lichVmUploadDatabase = target.uploadDatabase,
                lichVmScriptsDirectory = target.scriptsDirectoryOverride,
                lichVmDatabasePath = target.databasePathOverride,
                lichVmSyncBackDb3 = target.syncBackDb3,
                lichVmLogsDirectory = target.lichLogsDir.ifBlank { null },
            )
        }
        return Result.success(persisted)
    }

    fun observeShowImages(): Flow<Boolean> = clientConfigStore.observeClient().map { it.showImages }

    fun observeSuppressPrompts(): Flow<Boolean> = clientConfigStore.observeClient().map { it.suppressPrompts }

    fun observeShowNewTabUberBar(): Flow<Boolean> = clientConfigStore.observeClient().map { it.showNewTabUberBar }

    /** The current value without observing; the group reads it when it publishes mirrors. */
    fun currentShowNewTabUberBar(): Boolean = clientConfigStore.currentClient().showNewTabUberBar

    suspend fun putLoggingPath(value: String) {
        clientConfigStore.mutateClient { it.copy(logPath = value) }
    }

    suspend fun putLoggingType(value: LogType) {
        clientConfigStore.mutateClient { it.copy(logType = value.name) }
    }

    suspend fun putLoggingTimestamps(value: Boolean) {
        clientConfigStore.mutateClient { it.copy(logTimestamps = value) }
    }

    suspend fun putTheme(value: ThemeSetting) {
        clientConfigStore.mutateClient { it.copy(theme = value.name) }
    }

    suspend fun putCompassStyle(value: CompassStyle) {
        clientConfigStore.mutateClient { it.copy(compassStyle = value.name) }
    }

    suspend fun putSkinFile(value: String?) {
        clientConfigStore.mutateClient { it.copy(skinFile = value) }
    }

    suspend fun putReleaseChannel(value: ReleaseChannelSetting) {
        clientConfigStore.mutateClient { it.copy(releaseChannel = value.name) }
    }

    suspend fun putMaxScrollLines(value: Int?) {
        clientConfigStore.mutateClient { it.copy(scrollback = value) }
    }

    suspend fun putMinCommandLength(value: Int?) {
        clientConfigStore.mutateClient { it.copy(minCommandLength = value) }
    }

    suspend fun putMarkLinks(value: Boolean) {
        clientConfigStore.mutateClient { it.copy(markLinks = value) }
    }

    suspend fun putShowImages(value: Boolean) {
        clientConfigStore.mutateClient { it.copy(showImages = value) }
    }

    suspend fun putSuppressPrompts(value: Boolean) {
        clientConfigStore.mutateClient { it.copy(suppressPrompts = value) }
    }

    suspend fun putShowNewTabUberBar(value: Boolean) {
        clientConfigStore.mutateClient { it.copy(showNewTabUberBar = value) }
    }

    // --- SQLite helpers ---

    private suspend fun get(key: String): String? = clientSettingDao.getByKey(key)

    private fun observe(key: String): Flow<String?> = clientSettingDao.observeByKey(key)

    private suspend fun getInt(key: String): Int? = get(key)?.toIntOrNull()

    private suspend fun getBoolean(key: String): Boolean? = get(key)?.toBoolean()

    private suspend fun putInt(
        key: String,
        value: Int,
    ) {
        put(key, value.toString())
    }

    private suspend fun putBoolean(
        key: String,
        value: Boolean,
    ) {
        put(key, value.toString())
    }

    private suspend fun put(
        key: String,
        value: String?,
    ) {
        persistToDatabase(settingsProblems, "your application settings") {
            clientSettingDao.save(ClientSettingEntity(key, value))
        }
    }

    companion object {
        const val DEFAULT_MAX_SCROLL_LINES = 2_000
        const val DEFAULT_MIN_COMMAND_LENGTH = 3
        const val DEFAULT_HISTORY_SIZE = 1_000
        const val SCROLLBACK_KEY = "scrollback"
        const val MARK_LINKS_KEY = "markLinks"
        const val SHOW_IMAGES_KEY = "showImages"
        const val RELEASE_CHANNEL_KEY = "releaseChannel"
    }
}
