package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import warlockfe.warlock3.core.prefs.config.AliasConfig
import warlockfe.warlock3.core.prefs.config.CharacterConfig
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.prefs.config.GLOBAL_CHARACTER_ID
import warlockfe.warlock3.core.prefs.config.toConfig
import warlockfe.warlock3.core.prefs.config.toEntity
import warlockfe.warlock3.core.prefs.models.AliasEntity
import warlockfe.warlock3.core.text.Alias
import kotlin.uuid.Uuid

class AliasRepository(
    private val store: CharacterConfigStore,
) {
    /** Patterns of aliases in [store] that fail to compile as a regular expression. */
    val invalidAliases: StateFlow<List<String>> = DerivedStateFlow(store.configs, ::findInvalidAliases)

    fun observeForCharacter(characterId: String): Flow<List<Alias>> =
        observeConfigs(characterId)
            .distinctUntilChanged()
            .map { configs -> configs.mapNotNull(::tryCompileAlias) }

    fun observeByCharacter(characterId: String): Flow<List<AliasEntity>> =
        store.observe(characterId).map { config -> config.aliases.map { it.toEntity(characterId) } }

    suspend fun save(alias: AliasEntity) {
        val config = alias.toConfig()
        store.mutate(alias.characterId) { current ->
            current.copy(aliases = current.aliases.upsert(config))
        }
    }

    suspend fun deleteById(id: Uuid) {
        val idString = id.toString()
        val owner =
            store.snapshot().entries.firstOrNull { (_, config) ->
                config.aliases.any { it.id == idString }
            } ?: return
        store.mutate(owner.key) { current ->
            current.copy(aliases = current.aliases.filterNot { it.id == idString })
        }
    }

    private fun observeConfigs(characterId: String): Flow<List<AliasConfig>> =
        if (characterId == GLOBAL_CHARACTER_ID) {
            store.observe(characterId).map { it.aliases }
        } else {
            combine(store.observe(characterId), store.observe(GLOBAL_CHARACTER_ID)) { own, global ->
                own.aliases + global.aliases
            }
        }
}

private fun findInvalidAliases(configs: Map<String, CharacterConfig>): List<String> =
    configs.values
        .flatMap { it.aliases }
        .mapNotNull { if (tryCompileAlias(it) == null) it.pattern else null }

private fun tryCompileAlias(config: AliasConfig): Alias? =
    try {
        Alias(config.pattern, config.replacement)
    } catch (_: Exception) {
        null
    }

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class DerivedStateFlow<T, R>(
    private val source: StateFlow<T>,
    private val transform: (T) -> R,
) : StateFlow<R> {
    override val value: R
        get() = transform(source.value)

    override val replayCache: List<R>
        get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<R>): Nothing {
        var hasLast = false
        var last: R? = null
        source.collect { upstream ->
            val next = transform(upstream)
            if (!hasLast || next != last) {
                hasLast = true
                last = next
                collector.emit(next)
            }
        }
    }
}

// Mirror the old table's uniqueness (id primary key): replace a matching alias in place (so an edit
// keeps its position) and drop any other entry colliding on id or pattern; a new one is appended.
private fun List<AliasConfig>.upsert(item: AliasConfig): List<AliasConfig> {
    val existingIndex = indexOfFirst { it.id == item.id || it.pattern == item.pattern }
    if (existingIndex < 0) return this + item
    return mapIndexedNotNull { index, existing ->
        when {
            index == existingIndex -> item
            existing.id == item.id || existing.pattern == item.pattern -> null
            else -> existing
        }
    }
}
