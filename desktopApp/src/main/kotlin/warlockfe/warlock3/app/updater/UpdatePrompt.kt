package warlockfe.warlock3.app.updater

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import co.touchlab.kermit.Logger
import dev.nucleusframework.updater.NucleusUpdater
import dev.nucleusframework.updater.UpdateInfo
import dev.nucleusframework.updater.UpdateResult
import dev.nucleusframework.updater.exception.NetworkException
import dev.nucleusframework.updater.provider.GitHubProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.jewel.ui.component.HorizontalProgressBar
import org.jetbrains.jewel.ui.component.Text
import warlockfe.warlock3.compose.shim.WarlockButton
import warlockfe.warlock3.compose.shim.WarlockDialog
import warlockfe.warlock3.compose.shim.WarlockOutlinedButton
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import java.net.http.HttpTimeoutException

/** An updater for every release channel the user's setting says to check, from Warlock's GitHub releases. */
internal fun buildUpdater(
    appVersion: String,
    clientSettings: ClientSettingRepository,
): ChannelUpdater {
    val channelSetting = runBlocking { clientSettings.getReleaseChannel() }
    return ChannelUpdater(
        channelSetting.channelsToCheck(appVersion).map { channelName ->
            NucleusUpdater {
                provider = GitHubProvider(owner = "Buckwheet", repo = "warlock3")
                channel = channelName
                currentVersion = appVersion
            }
        },
    )
}

/**
 * Checks for an update once, when [checkOnLaunch], and shows the update dialog while [showDialog].
 * The check raises the dialog itself when it finds an update the user can install and has not said
 * to ignore.
 */
@Composable
internal fun UpdatePrompt(
    updater: ChannelUpdater,
    updateSupported: Boolean,
    checkOnLaunch: Boolean,
    clientSettings: ClientSettingRepository,
    logger: Logger,
    showDialog: Boolean,
    onShowDialogChange: (Boolean) -> Unit,
    onOutcome: (success: Boolean, errorCategory: String?) -> Unit = { _, _ -> },
    onBeforeRestart: suspend () -> Unit = {},
) {
    var availableUpdate: UpdateInfo? by remember { mutableStateOf(null) }
    val currentOnShowDialogChange by rememberUpdatedState(onShowDialogChange)
    val currentOnOutcome by rememberUpdatedState(onOutcome)

    if (checkOnLaunch) {
        LaunchedEffect(Unit) {
            // Only the network check runs off the main thread; the state it leads to is set here.
            val result = withContext(Dispatchers.IO) { updater.checkForUpdates() }
            reportUpdaterCheckOutcome(result, updateSupported) { s, c -> currentOnOutcome(s, c) }
            when (result) {
                is UpdateResult.Available -> {
                    availableUpdate = result.info
                    if (updateSupported && !clientSettings.getIgnoreUpdates()) {
                        currentOnShowDialogChange(true)
                    }
                }

                is UpdateResult.NotAvailable -> {
                    availableUpdate = null
                }

                is UpdateResult.Error -> {
                    logger.e(result.exception) { "Update check failed" }
                }
            }
        }
    }

    if (showDialog) {
        UpdateDialog(
            updater = updater,
            updateSupported = updateSupported,
            availableUpdate = availableUpdate,
            clientSettings = clientSettings,
            logger = logger,
            onDismiss = { onShowDialogChange(false) },
            onOutcome = onOutcome,
            onBeforeRestart = onBeforeRestart,
        )
    }
}

@Composable
private fun UpdateDialog(
    updater: ChannelUpdater,
    updateSupported: Boolean,
    availableUpdate: UpdateInfo?,
    clientSettings: ClientSettingRepository,
    logger: Logger,
    onDismiss: () -> Unit,
    onOutcome: (success: Boolean, errorCategory: String?) -> Unit,
    onBeforeRestart: suspend () -> Unit,
) {
    var downloadProgress: Double? by remember { mutableStateOf(null) }
    var downloadedFile: File? by remember { mutableStateOf(null) }
    val scope = rememberCoroutineScope()

    WarlockDialog(
        onCloseRequest = onDismiss,
        title = "Warlock update available",
        width = 400.dp,
        height = 340.dp,
    ) {
        Column(Modifier.fillMaxSize()) {
            Text("Current version: ${updater.currentVersion}")
            if (updateSupported) {
                Text("Update version: ${availableUpdate?.version ?: "No update available"}")
            } else {
                Text("Automated updates are not supported for your installation")
            }
            downloadProgress?.let { percent ->
                Spacer(Modifier.padding(top = 8.dp))
                Text("Downloading: ${percent.toInt()}%")
                HorizontalProgressBar(
                    progress = (percent / 100.0).toFloat(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                val ignoreUpdates by clientSettings
                    .observeIgnoreUpdates()
                    .collectAsState(false)
                if (!ignoreUpdates) {
                    WarlockOutlinedButton(
                        onClick = {
                            scope.launch {
                                clientSettings.putIgnoreUpdates(true)
                                onDismiss()
                            }
                        },
                        text = "Ignore updates",
                    )
                } else {
                    WarlockOutlinedButton(
                        onClick = {
                            scope.launch {
                                clientSettings.putIgnoreUpdates(false)
                            }
                        },
                        text = "Stop ignoring updates",
                    )
                }
                Spacer(Modifier.padding(horizontal = 4.dp))
                WarlockOutlinedButton(
                    onClick = onDismiss,
                    text = "Close",
                )
                Spacer(Modifier.padding(horizontal = 4.dp))
                WarlockButton(
                    onClick = {
                        val info = availableUpdate ?: return@WarlockButton
                        val file = downloadedFile
                        if (file != null) {
                            updater.installAndRestart(file)
                            return@WarlockButton
                        }
                        scope.launch {
                            clientSettings.putIgnoreUpdates(false)
                            try {
                                updater.downloadUpdate(info).collect { progress ->
                                    downloadProgress = progress.percent
                                    progress.file?.let { downloadedFile = it }
                                }
                                val file = requireNotNull(downloadedFile) { "Update download produced no installer" }
                                onOutcome(true, null)
                                onBeforeRestart()
                                runCatching { updater.installAndRestart(file) }.onFailure {
                                    ensureActive()
                                    logger.e(it) { "Update install failed" }
                                    downloadProgress = null
                                }
                            } catch (e: Exception) {
                                ensureActive()
                                onOutcome(false, updaterErrorCategory(e))
                                logger.e(e) { "Update download failed" }
                                downloadProgress = null
                            }
                        }
                    },
                    enabled = availableUpdate != null && updateSupported && downloadProgress == null,
                    text = if (downloadedFile != null) "Install & restart" else "Update",
                )
            }
        }
    }
}

private val HTTP_STATUS_CODE = Regex("""\bHTTP [1-5]\d\d\b""")

internal fun updaterErrorCategory(error: Throwable?): String {
    val causes = generateSequence(error) { it.cause }.toList()
    val net = causes.any { it is HttpTimeoutException || it is ConnectException || it is UnknownHostException || it is SocketException }
    return when {
        net -> "network"
        causes.any { it is NetworkException && it.message?.let(HTTP_STATUS_CODE::containsMatchIn) == true } -> "http"
        causes.any { it is IOException } -> "io"
        causes.any { it is NetworkException } -> "network"
        else -> "other"
    }
}

internal fun reportUpdaterCheckOutcome(
    result: UpdateResult,
    updateSupported: Boolean,
    onOutcome: (success: Boolean, errorCategory: String?) -> Unit,
) {
    if (!updateSupported) return
    if (result is UpdateResult.Error) onOutcome(false, updaterErrorCategory(result.exception)) else onOutcome(true, null)
}
