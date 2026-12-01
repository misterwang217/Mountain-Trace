package com.example.shanji.dev.data

import androidx.room.*

@Entity(tableName = "personal_routes", indices = [Index(value = ["sourceRouteId", "sourceVersionId"], unique = true)])
data class PersonalRouteRow(
    @PrimaryKey val id: String,
    val title: String,
    val revision: Long,
    val gpxBytes: ByteArray,
    val sha256: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val sourceRouteId: String? = null,
    val sourceVersionId: String? = null,
    val sourceSha256: String? = null,
    val downloadedAtMs: Long? = null,
)

/** Deliberately no route foreign key: deleting a plan must never delete its evidence. */
@Entity(tableName = "activity_route_snapshots")
data class ActivityRouteSnapshotRow(
    @PrimaryKey val sessionId: String,
    val referenceState: String,
    val capturedAtMs: Long,
    val routeId: String? = null,
    val title: String? = null,
    val localRevision: Long? = null,
    val gpxBytes: ByteArray? = null,
    val sha256: String? = null,
    val sourceRouteId: String? = null,
    val sourceVersionId: String? = null,
    val sourceSha256: String? = null,
)

@Dao
interface PersonalRouteDao {
    @Query("SELECT * FROM personal_routes WHERE id=:id") fun get(id: String): PersonalRouteRow?
    @Query("SELECT * FROM personal_routes ORDER BY updatedAtMs DESC,id") fun list(): List<PersonalRouteRow>
    @Query("SELECT * FROM personal_routes WHERE sourceRouteId=:route AND sourceVersionId=:version")
    fun source(route: String, version: String): PersonalRouteRow?
    @Insert fun insert(row: PersonalRouteRow)
    @Query("UPDATE personal_routes SET title=:title,gpxBytes=:bytes,sha256=:hash,updatedAtMs=:at,revision=revision+1 WHERE id=:id AND revision=:revision")
    fun edit(id: String, revision: Long, title: String, bytes: ByteArray, hash: String, at: Long): Int
    @Query("UPDATE personal_routes SET title=:title,updatedAtMs=:at WHERE id=:id AND revision=:revision AND title=:expectedTitle AND updatedAtMs=:expectedAt")
    fun rename(id: String, revision: Long, expectedTitle: String, expectedAt: Long, title: String, at: Long): Int
    @Query("DELETE FROM personal_routes WHERE id=:id AND revision=:revision") fun delete(id: String, revision: Long): Int
    @Insert fun insertSnapshot(row: ActivityRouteSnapshotRow)
    @Query("SELECT * FROM activity_route_snapshots WHERE sessionId=:sessionId")
    fun snapshot(sessionId: String): ActivityRouteSnapshotRow?
    @Query("SELECT * FROM activity_route_snapshots ORDER BY sessionId")
    fun allSnapshots(): List<ActivityRouteSnapshotRow>
    @Query("DELETE FROM activity_route_snapshots WHERE sessionId=:sessionId")
    fun deleteSnapshot(sessionId: String): Int
}
