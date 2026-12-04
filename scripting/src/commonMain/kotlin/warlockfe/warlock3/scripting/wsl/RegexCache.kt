package warlockfe.warlock3.scripting.wsl

import kotlinx.coroutines.sync.Mutex

/**
 * Compiled patterns keyed by their source text. Past [capacity] the oldest entry is dropped.
 * A script that finds the lock held compiles its pattern without caching it, so the cache never blocks a script.
 */
internal class RegexCache(
    private val capacity: Int,
) {
    internal val mutex = Mutex()
    private val patterns = LinkedHashMap<String, Regex>()

    internal val size: Int get() = patterns.size

    fun get(pattern: String): Regex {
        if (!mutex.tryLock()) return pattern.toRegex()
        try {
            patterns[pattern]?.let { return it }
            // An invalid pattern throws here, before anything is cached.
            val regex = pattern.toRegex()
            if (patterns.size >= capacity) patterns.remove(patterns.keys.first())
            patterns[pattern] = regex
            return regex
        } finally {
            mutex.unlock()
        }
    }
}

internal val containsRegexCache = RegexCache(capacity = 64)
