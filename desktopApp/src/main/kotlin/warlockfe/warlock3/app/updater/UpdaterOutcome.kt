package warlockfe.warlock3.app.updater

import dev.nucleusframework.updater.UpdateResult
import dev.nucleusframework.updater.exception.NetworkException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import java.net.http.HttpTimeoutException

/** How an updater failure reads in telemetry: a fixed category, never the exception's text. */
internal fun updaterErrorCategory(error: Throwable?): String {
    val causes = generateSequence(error) { it.cause }.toList()
    return when {
        causes.any {
            it is HttpTimeoutException || it is ConnectException || it is UnknownHostException || it is SocketException
        } -> "network"

        causes.any { it is NetworkException && it.message?.startsWith("HTTP ") == true } -> "http"

        causes.any { it is IOException } -> "io"

        causes.any { it is NetworkException } -> "network"

        else -> "other"
    }
}

/** Reports a completed update check, with the error category when the check failed. */
internal fun reportUpdaterCheckOutcome(
    result: UpdateResult,
    onOutcome: (success: Boolean, errorCategory: String?) -> Unit,
) {
    if (result is UpdateResult.Error) {
        onOutcome(false, updaterErrorCategory(result.exception))
    } else {
        onOutcome(true, null)
    }
}
