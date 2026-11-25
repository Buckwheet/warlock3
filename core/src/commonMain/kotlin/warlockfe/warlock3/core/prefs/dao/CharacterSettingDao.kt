package warlockfe.warlock3.core.prefs.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow
import warlockfe.warlock3.core.prefs.models.CharacterSettingEntity

@Dao
interface CharacterSettingDao {
    @Query("SELECT value FROM CharacterSetting WHERE `key` = :key AND characterId = :characterId")
    suspend fun getByKey(
        key: String,
        characterId: String,
    ): String?

    @Query("SELECT value FROM CharacterSetting WHERE `key` = :key AND characterId = :characterId")
    fun observeByKey(
        key: String,
        characterId: String,
    ): Flow<String?>

    @Query("SELECT * FROM CharacterSetting WHERE characterId = :characterId")
    suspend fun getByCharacter(characterId: String): List<CharacterSettingEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(characterSetting: CharacterSettingEntity)

    /**
     * Stores a value only when the character has none for that key yet, returning the row id, or -1
     * when an existing value was kept. A first session's defaults use this so they cannot replace
     * what another session has since saved.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(characterSetting: CharacterSettingEntity): Long

    /**
     * Replaces the value only while it still equals [expected], returning the number of rows changed
     * (zero when another session has stored a different value since). An automatic save uses this
     * so it cannot overwrite what another session wrote.
     */
    @Query("UPDATE CharacterSetting SET value = :value WHERE `key` = :key AND characterId = :characterId AND value = :expected")
    suspend fun updateIfMatches(
        characterId: String,
        key: String,
        expected: String,
        value: String,
    ): Int

    @Query("DELETE FROM CharacterSetting WHERE `key` = :key AND characterId = :characterId")
    suspend fun delete(
        key: String,
        characterId: String,
    )

    @Query("DELETE FROM CharacterSetting WHERE characterId = :characterId")
    suspend fun deleteByCharacter(characterId: String)
}
