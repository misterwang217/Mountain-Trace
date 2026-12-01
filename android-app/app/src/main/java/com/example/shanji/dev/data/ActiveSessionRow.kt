package com.example.shanji.dev.data

import androidx.room.*

/** A working GPS session is never an Activity until finalization completes. */
@Entity(tableName = "active_sessions", indices = [
    Index(value = ["activeSlot"], unique = true),
    Index(value = ["journalRelativePath"], unique = true),
])
data class ActiveSessionRow(
    @PrimaryKey val id: String,
    val activeSlot: String?,
    val state: String,
    val journalRelativePath: String,
    val workingGpxRelativePath: String?,
    val finalAssetId: String?,
    val finalRelativePath: String?,
    val startedAtMs: Long,
    val lastStateAtMs: Long,
    val lastCheckpointAtMs: Long?,
    val durableSequence: Long,
    val durablePointCount: Long,
    val currentSegmentNo: Int,
    val journalFormatVersion: String,
    val recoveryReason: String?,
    val failureCode: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val revision: Long,
)

@Dao
interface ActiveSessionDao {
    @Query("SELECT * FROM active_sessions WHERE id=:id") fun session(id: String): ActiveSessionRow?
    @Query("SELECT * FROM active_sessions WHERE activeSlot='primary' LIMIT 1") fun active(): ActiveSessionRow?
    @Query("SELECT * FROM active_sessions WHERE state='finalizing' ORDER BY createdAtMs") fun finalizing(): List<ActiveSessionRow>
    @Insert fun insert(row: ActiveSessionRow)

    @Query("""UPDATE active_sessions SET state='finalizing', finalAssetId=:assetId,
        finalRelativePath=:relativePath, lastStateAtMs=:at, updatedAtMs=:at,
        recoveryReason=NULL, failureCode=NULL, revision=revision+1
        WHERE id=:id AND state=:fromState AND activeSlot='primary' AND revision=:revision""")
    fun beginFinalization(id: String, fromState: String, assetId: String, relativePath: String,
        at: Long, revision: Long): Int

    @Query("""UPDATE active_sessions SET state='completed', activeSlot=NULL,
        lastStateAtMs=:at, updatedAtMs=:at, recoveryReason=NULL, failureCode=NULL,
        revision=revision+1 WHERE id=:id AND state='finalizing' AND activeSlot='primary'
        AND revision=:revision""")
    fun completeFinalization(id: String, at: Long, revision: Long): Int

    @Query("""UPDATE active_sessions SET state=:toState, lastStateAtMs=:at, updatedAtMs=:at,
        currentSegmentNo=:segment, recoveryReason=:reason, revision=revision+1
        WHERE id=:id AND state=:fromState AND activeSlot='primary' AND revision=:revision""")
    fun transition(id: String, fromState: String, toState: String, segment: Int,
        reason: String?, at: Long, revision: Long): Int

    @Query("""UPDATE active_sessions SET durableSequence=:sequence, durablePointCount=durablePointCount+1,
        lastCheckpointAtMs=:at, updatedAtMs=:at, revision=revision+1
        WHERE id=:id AND state='recording' AND activeSlot='primary' AND currentSegmentNo=:segment
        AND revision=:revision AND durableSequence<:sequence""")
    fun checkpoint(id: String, sequence: Long, segment: Int, at: Long, revision: Long): Int

    @Query("""UPDATE active_sessions SET state='abandoned_empty', activeSlot=NULL,
        lastStateAtMs=:at, updatedAtMs=:at, recoveryReason='user_abandoned_empty',
        failureCode='EMPTY_SESSION_ABANDONED_BY_USER', revision=revision+1
        WHERE id=:id AND activeSlot='primary'
        AND state IN ('starting','recording','paused','recoverable')
        AND revision=:revision AND durableSequence=0 AND durablePointCount=0""")
    fun abandonEmpty(id: String, revision: Long, at: Long): Int
}
