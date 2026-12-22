// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import com.heartline.phone.emergency.EmergencyEpisode
import com.heartline.phone.emergency.EmergencyReceipt
import com.heartline.phone.emergency.Signal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Entity(tableName = "emergency_contacts")
data class EmergencyDirectoryEntity(
    @PrimaryKey val id: Int = 1,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmergencyDirectoryEntity) return false
        return id == other.id && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = 31 * id + payload.contentHashCode()
}

@Entity(tableName = "emergency_events")
data class EmergencyEpisodeEntity(
    @PrimaryKey val id: String,
    val at: Long,
    val signals: String,
    val phase: String,
    val revision: String,
    val due: Long,
    val boot: Int,
    val origin: String,
) {
    fun toEpisode(): EmergencyEpisode = EmergencyEpisode(
        id = id,
        at = at,
        signals = try {
            storedEmergencyJson.decodeFromString<List<Signal>>(signals)
        } catch (_: kotlinx.serialization.SerializationException) {
            emptyList()
        },
        phase = phase,
        revision = revision,
        due = due,
        boot = boot,
        origin = origin,
    )
}

private val storedEmergencyJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@Entity(tableName = "emergency_delivery", primaryKeys = ["event", "person", "part"])
data class EmergencyReceiptEntity(
    val event: String,
    val person: String,
    val part: Int,
    val status: String,
) {
    fun toReceipt(): EmergencyReceipt = EmergencyReceipt(event, person, part, status)
}

@Dao
interface EmergencyDao {
    @Query("SELECT * FROM emergency_contacts LIMIT 1")
    suspend fun directory(): EmergencyDirectoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(directory: EmergencyDirectoryEntity)

    @Query("DELETE FROM emergency_contacts")
    suspend fun reset()

    @Query("SELECT * FROM emergency_events ORDER BY `at` DESC")
    fun history(): Flow<List<EmergencyEpisodeEntity>>

    @Query("SELECT * FROM emergency_delivery")
    fun receipts(): Flow<List<EmergencyReceiptEntity>>

    @Query("SELECT * FROM emergency_events WHERE id = :id")
    suspend fun event(id: String): EmergencyEpisodeEntity?

    @Query("SELECT * FROM emergency_events WHERE phase = 'Countdown' LIMIT 1")
    suspend fun pending(): EmergencyEpisodeEntity?

    @Query("SELECT * FROM emergency_events WHERE `at` >= :since")
    suspend fun recent(since: Long): List<EmergencyEpisodeEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(event: EmergencyEpisodeEntity): Long

    @Update
    suspend fun update(event: EmergencyEpisodeEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun claim(parts: List<EmergencyReceiptEntity>): List<Long>

    @Query(
        "UPDATE emergency_delivery SET status = :status " +
            "WHERE event = :id AND person = :person AND part = :part AND status IN ('Unknown', 'Sent')",
    )
    suspend fun result(id: String, person: String, part: Int, status: String)

    @Query("DELETE FROM emergency_delivery WHERE event IN (SELECT id FROM emergency_events WHERE `at` < :before)")
    suspend fun pruneReceipts(before: Long)

    @Query("DELETE FROM emergency_events WHERE `at` < :before")
    suspend fun pruneEvents(before: Long)

    @Query("DELETE FROM emergency_events")
    suspend fun clearEvents()
}

/** Room-backed store for encrypted trusted contact settings and emergency alert logs. */
class EmergencyRepository internal constructor(
    private val dao: EmergencyDao,
) {
    suspend fun loadDirectory(): ByteArray? = dao.directory()?.payload

    suspend fun saveDirectory(payload: ByteArray) = dao.save(EmergencyDirectoryEntity(payload = payload))

    suspend fun resetDirectory() = dao.reset()

    fun history(): Flow<List<EmergencyEpisode>> = dao.history().map { rows -> rows.map { it.toEpisode() } }

    fun receipts(): Flow<List<EmergencyReceipt>> = dao.receipts().map { rows -> rows.map { it.toReceipt() } }

    suspend fun pending(): EmergencyEpisode? = dao.pending()?.toEpisode()

    suspend fun recent(sinceMs: Long): List<EmergencyEpisode> = dao.recent(sinceMs).map { it.toEpisode() }

    suspend fun insert(episode: EmergencyEpisode): Long = dao.insert(episode.toEntity())

    suspend fun update(episode: EmergencyEpisode) = dao.update(episode.toEntity())

    suspend fun claim(parts: List<EmergencyReceipt>): List<Long> = dao.claim(
        parts.map { EmergencyReceiptEntity(it.event, it.person, it.part, it.status) },
    )

    suspend fun recordResult(eventId: String, personId: String, part: Int, status: String) =
        dao.result(eventId, personId, part, status)

    suspend fun pruneBefore(beforeMs: Long) {
        dao.pruneReceipts(beforeMs)
        dao.pruneEvents(beforeMs)
    }

    suspend fun clearAll() {
        dao.pruneReceipts(Long.MAX_VALUE)
        dao.clearEvents()
    }

    private fun EmergencyEpisode.toEntity() = EmergencyEpisodeEntity(
        id = id,
        at = at,
        signals = Json.encodeToString(signals),
        phase = phase,
        revision = revision,
        due = due,
        boot = boot,
        origin = origin,
    )
}
