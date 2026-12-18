@file:OptIn(ExperimentalForeignApi::class)

package warlockfe.warlock3.core.script

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import platform.posix.AF_UNSPEC
import platform.posix.NI_NUMERICHOST
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.getnameinfo

internal actual suspend fun resolveHostAddresses(host: String): List<String> =
    withContext(Dispatchers.Default) {
        memScoped {
            val hints = alloc<addrinfo>()
            hints.ai_flags = 0
            hints.ai_family = AF_UNSPEC
            hints.ai_socktype = SOCK_STREAM
            hints.ai_protocol = 0
            val result = alloc<CPointerVar<addrinfo>>()
            val status = getaddrinfo(host, null, hints.ptr, result.ptr)
            if (status != 0) throw IOException("could not resolve $host")
            val first = result.value ?: throw IOException("could not resolve $host")
            val addresses = mutableListOf<String>()
            val buffer = ByteArray(46)
            try {
                var info: CPointer<addrinfo>? = first
                while (info != null) {
                    val entry = info.pointed
                    val address = entry.ai_addr
                    if (address != null) {
                        val text =
                            buffer.usePinned { pinned ->
                                val rc =
                                    getnameinfo(
                                        address,
                                        entry.ai_addrlen,
                                        pinned.addressOf(0),
                                        buffer.size.convert(),
                                        null,
                                        0u,
                                        NI_NUMERICHOST,
                                    )
                                if (rc == 0) pinned.addressOf(0).toKString() else null
                            }
                        if (text != null) addresses += text
                    }
                    info = entry.ai_next
                }
            } finally {
                freeaddrinfo(first)
            }
            addresses
        }
    }
