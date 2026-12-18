package warlockfe.warlock3.core.script

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetAddress

internal actual suspend fun resolveHostAddresses(host: String): List<String> =
    withContext(Dispatchers.IO) {
        InetAddress.getAllByName(host).map { it.hostAddress }
    }
