package warlockfe.warlock3.compose.ui.settings

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import warlockfe.warlock3.core.client.GameCharacter
import warlockfe.warlock3.core.lichvm.LichVmUploadSettings
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.prefs.ReleaseChannelSetting
import warlockfe.warlock3.core.prefs.ThemeSetting
import warlockfe.warlock3.core.prefs.config.GLOBAL_CHARACTER_ID
import warlockfe.warlock3.core.prefs.repositories.CharacterSettingsRepository
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.MAX_TYPE_AHEAD_KEY
import warlockfe.warlock3.core.prefs.repositories.SCRIPT_COMMAND_PREFIX_KEY
import warlockfe.warlock3.core.prefs.repositories.ScriptDirRepository
import warlockfe.warlock3.core.util.LogSettings
import warlockfe.warlock3.core.util.LogType
import warlockfe.warlock3.wrayth.settings.WraythImporter

class GeneralSettingsViewModel(
    initialCharacter: GameCharacter?,
    private val characterSettingsRepository: CharacterSettingsRepository,
    private val scriptDirRepository: ScriptDirRepository,
    private val clientSettingRepository: ClientSettingRepository,
    private val wraythImporter: WraythImporter,
) : ViewModel() {
    private val _currentCharacter = MutableStateFlow(initialCharacter)
    val currentCharacter: StateFlow<GameCharacter?> = _currentCharacter.asStateFlow()

    val markLinks: StateFlow<Boolean> =
        clientSettingRepository.observeMarkLinks().stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val showImages: StateFlow<Boolean> =
        clientSettingRepository.observeShowImages().stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val suppressPrompts: StateFlow<Boolean> =
        clientSettingRepository.observeSuppressPrompts().stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val showNewTabUberBar: StateFlow<Boolean> =
        clientSettingRepository.observeShowNewTabUberBar().stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val autoConnectLastConnection: StateFlow<Boolean> =
        clientSettingRepository
            .observeAutoConnectLastConnection()
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val theme: StateFlow<ThemeSetting?> =
        clientSettingRepository.observeTheme().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val releaseChannel: StateFlow<ReleaseChannelSetting?> =
        clientSettingRepository.observeReleaseChannel().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val skinFile: StateFlow<String?> =
        clientSettingRepository.observeSkinFile().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val logSettings: StateFlow<LogSettings?> =
        clientSettingRepository.observeLogSettings().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Lich MicroVM settings drafts live in the ViewModel rather than saved instance state, so an
    // unsaved token is never written to navigation arguments or a SavedStateHandle. The masked
    // field renders these states directly.
    val lichVmBaseUrlState = TextFieldState()
    val lichVmControlTokenState = TextFieldState()
    val lichVmLogsDirectoryState = TextFieldState()

    var lichVmError by mutableStateOf<String?>(null)
        private set

    var lichVmSaved by mutableStateOf(false)
        private set

    var lichVmSaving by mutableStateOf(false)
        private set

    var lichVmUploadScripts by mutableStateOf(false)
        private set

    var lichVmUploadDatabase by mutableStateOf(false)
        private set

    var lichVmScriptsDirectory by mutableStateOf<String?>(null)
        private set

    var lichVmDatabasePath by mutableStateOf<String?>(null)
        private set

    val lichVmUploadSettings: LichVmUploadSettings
        get() =
            LichVmUploadSettings(
                uploadScripts = lichVmUploadScripts,
                uploadDatabase = lichVmUploadDatabase,
                scriptsDirectory = lichVmScriptsDirectory,
                databasePath = lichVmDatabasePath,
            )

    private var lichVmLoadedSettings: LichVmSettings = LichVmSettings()

    init {
        val settings = clientSettingRepository.getLichVmSettings()
        lichVmLoadedSettings = settings
        lichVmBaseUrlState.setTextAndPlaceCursorAtEnd(settings.baseUrl)
        lichVmControlTokenState.setTextAndPlaceCursorAtEnd(settings.controlToken)
        lichVmLogsDirectoryState.setTextAndPlaceCursorAtEnd(settings.lichLogsDir)
        applyLichVmUploadSettings(settings)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val scriptDirs: StateFlow<List<String>> =
        _currentCharacter
            .flatMapLatest { character ->
                scriptDirRepository.observeScriptDirs(characterId = character?.id ?: GLOBAL_CHARACTER_ID)
            }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val defaultScriptDir: String
        get() = scriptDirRepository.getDefaultDir()

    fun selectCharacter(character: GameCharacter?) {
        _currentCharacter.value = character
    }

    // The text fields read their stored value once and then write each edit from the view's own effects,
    // which cancel a write when the next edit arrives, so these suspend instead of launching.

    suspend fun getMaxScrollLines(): Int = clientSettingRepository.observeMaxScrollLines().first()

    suspend fun putMaxScrollLines(value: Int?) {
        clientSettingRepository.putMaxScrollLines(value)
    }

    suspend fun getMinCommandLength(): Int = clientSettingRepository.observeMinCommandLength().first()

    suspend fun putMinCommandLength(value: Int?) {
        clientSettingRepository.putMinCommandLength(value)
    }

    suspend fun getMaxTypeAhead(characterId: String): String? =
        characterSettingsRepository
            .observe(
                characterId = characterId,
                key = MAX_TYPE_AHEAD_KEY,
            ).first()

    fun saveMaxTypeAhead(
        characterId: String,
        value: String,
    ) {
        viewModelScope.launch {
            characterSettingsRepository.save(
                characterId = characterId,
                key = MAX_TYPE_AHEAD_KEY,
                value = value,
            )
        }
    }

    suspend fun getScriptCommandPrefix(characterId: String): String? =
        characterSettingsRepository.get(characterId, SCRIPT_COMMAND_PREFIX_KEY)

    suspend fun saveScriptCommandPrefix(
        characterId: String,
        value: String,
    ) {
        characterSettingsRepository.save(
            characterId = characterId,
            SCRIPT_COMMAND_PREFIX_KEY,
            value,
        )
    }

    fun putMarkLinks(value: Boolean) {
        viewModelScope.launch { clientSettingRepository.putMarkLinks(value) }
    }

    fun putShowImages(value: Boolean) {
        viewModelScope.launch { clientSettingRepository.putShowImages(value) }
    }

    fun putSuppressPrompts(value: Boolean) {
        viewModelScope.launch { clientSettingRepository.putSuppressPrompts(value) }
    }

    fun putShowNewTabUberBar(value: Boolean) {
        viewModelScope.launch { clientSettingRepository.putShowNewTabUberBar(value) }
    }

    fun putAutoConnectLastConnection(value: Boolean) {
        viewModelScope.launch { clientSettingRepository.putAutoConnectLastConnection(value) }
    }

    fun addScriptDir(path: String) {
        val characterId = characterId()
        viewModelScope.launch { scriptDirRepository.save(characterId, path) }
    }

    fun deleteScriptDir(path: String) {
        val characterId = characterId()
        viewModelScope.launch {
            scriptDirRepository.delete(
                characterId = characterId,
                path = path,
            )
        }
    }

    fun putTheme(value: ThemeSetting) {
        viewModelScope.launch { clientSettingRepository.putTheme(value) }
    }

    fun putReleaseChannel(value: ReleaseChannelSetting) {
        viewModelScope.launch { clientSettingRepository.putReleaseChannel(value) }
    }

    fun putSkinFile(value: String?) {
        viewModelScope.launch { clientSettingRepository.putSkinFile(value) }
    }

    fun putLoggingPath(value: String) {
        viewModelScope.launch { clientSettingRepository.putLoggingPath(value) }
    }

    fun putLoggingType(value: LogType) {
        viewModelScope.launch { clientSettingRepository.putLoggingType(value) }
    }

    fun putLoggingTimestamps(value: Boolean) {
        viewModelScope.launch { clientSettingRepository.putLoggingTimestamps(value) }
    }

    fun updateLichVmUploadScripts(enabled: Boolean) {
        lichVmUploadScripts = enabled
    }

    fun updateLichVmUploadDatabase(enabled: Boolean) {
        lichVmUploadDatabase = enabled
    }

    fun updateLichVmScriptsDirectory(path: String?) {
        lichVmScriptsDirectory = path?.trim()?.ifBlank { null }
    }

    fun updateLichVmDatabasePath(path: String?) {
        lichVmDatabasePath = path?.trim()?.ifBlank { null }
    }

    fun updateLichVmLogsDirectory(path: String?) {
        lichVmLogsDirectoryState.setTextAndPlaceCursorAtEnd(path?.trim().orEmpty())
    }

    private fun applyLichVmUploadSettings(settings: LichVmSettings) {
        lichVmUploadScripts = settings.uploadScripts
        lichVmUploadDatabase = settings.uploadDatabase
        lichVmScriptsDirectory = settings.scriptsDirectoryOverride
        lichVmDatabasePath = settings.databasePathOverride
    }

    /**
     * Saves the Lich MicroVM URL, API token and local-file upload settings together. Shows a
     * validation error on failure, and requires re-entering the token when the URL moves to a
     * different deployment origin.
     */
    fun saveLichVmSettings() {
        if (lichVmSaving) return
        lichVmSaving = true
        lichVmError = null
        lichVmSaved = false
        viewModelScope.launch {
            try {
                val initial = lichVmLoadedSettings
                val requested =
                    LichVmSettings(
                        baseUrl = lichVmBaseUrlState.text.toString(),
                        controlToken = lichVmControlTokenState.text.toString(),
                        uploadScripts = lichVmUploadScripts,
                        uploadDatabase = lichVmUploadDatabase,
                        scriptsDirectoryOverride = lichVmScriptsDirectory,
                        databasePathOverride = lichVmDatabasePath,
                        syncBackDb3 = lichVmLoadedSettings.syncBackDb3,
                        lichLogsDir = lichVmLogsDirectoryState.text.toString(),
                    )
                val requestedToken = requested.controlToken.trim()
                clientSettingRepository
                    .saveLichVmSettings(requested, previousSettings = initial)
                    .onSuccess { saved ->
                        lichVmLoadedSettings = saved
                        lichVmBaseUrlState.setTextAndPlaceCursorAtEnd(saved.baseUrl)
                        if (lichVmLogsDirectoryState.text.toString() != saved.lichLogsDir) {
                            lichVmLogsDirectoryState.setTextAndPlaceCursorAtEnd(saved.lichLogsDir)
                        }
                        applyLichVmUploadSettings(saved)
                        if (saved.controlToken.isEmpty() && lichVmControlTokenState.text.isNotEmpty()) {
                            lichVmControlTokenState.clearText()
                        } else if (saved.controlToken != lichVmControlTokenState.text.toString()) {
                            lichVmControlTokenState.setTextAndPlaceCursorAtEnd(saved.controlToken)
                        }
                        if (saved.controlToken.isEmpty() && saved.baseUrl.isNotEmpty() && requestedToken.isNotEmpty()) {
                            // The previous deployment's token was not carried over to a new origin.
                            lichVmError = "Re-enter the API token for the new Lich MicroVM URL."
                            lichVmSaved = false
                        } else {
                            lichVmError = null
                            lichVmSaved = true
                        }
                    }.onFailure { error ->
                        lichVmError = error.message ?: "Could not save Lich MicroVM settings."
                        lichVmSaved = false
                    }
            } finally {
                lichVmSaving = false
            }
        }
    }

    /** Imports a Wrayth settings file for the selected character, then hands [onResult] its messages. */
    fun importWraythFile(
        path: String,
        onResult: (List<String>) -> Unit,
    ) {
        val characterId = characterId()
        viewModelScope.launch {
            onResult(wraythImporter.importFile(characterId, Path(path)))
        }
    }

    private fun characterId(): String = _currentCharacter.value?.id ?: GLOBAL_CHARACTER_ID
}
