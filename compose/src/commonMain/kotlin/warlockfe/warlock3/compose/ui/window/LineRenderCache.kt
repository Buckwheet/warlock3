package warlockfe.warlock3.compose.ui.window

/**
 * Bounded least-recently-used cache for lazily rendered line content, such as the `AnnotatedString`
 * built for a line in the text stream. Recency is tracked by moving a key to the back of the
 * underlying insertion-ordered map on every access, and the eldest key is evicted once the cache
 * exceeds [maxEntries].
 */
class LineRenderCache<K, V>(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    @PublishedApi
    internal val entries = LinkedHashMap<K, V>()

    val size: Int
        get() = entries.size

    fun get(key: K): V? {
        if (!entries.containsKey(key)) return null
        val value = entries.remove(key)
        @Suppress("UNCHECKED_CAST")
        entries[key] = value as V
        return value
    }

    fun put(
        key: K,
        value: V,
    ) {
        entries.remove(key)
        entries[key] = value
        if (entries.size > maxEntries) {
            entries.remove(entries.keys.first())
        }
    }

    inline fun getOrPut(
        key: K,
        compute: () -> V,
    ): V {
        if (entries.containsKey(key)) {
            @Suppress("UNCHECKED_CAST")
            return get(key) as V
        }
        val value = compute()
        put(key, value)
        return value
    }

    fun remove(key: K): V? = entries.remove(key)

    fun clear() {
        entries.clear()
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 128
    }
}
