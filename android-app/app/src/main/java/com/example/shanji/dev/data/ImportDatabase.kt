package com.example.shanji.dev.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "track_assets", indices = [Index(value = ["contentKey"], unique = true), Index(value = ["relativePath"], unique = true)])
data class AssetRow(
    @PrimaryKey val id: String,
    val contentKey: String,
    val relativePath: String,
    val sha256: String,
    val byteSize: Long,
    val originalName: String?,
    val createdAtMs: Long,
    val verifiedAtMs: Long,
    val state: String = "ready",
    val coordinateSystem: String = "WGS84",
    val kind: String = "imported_original_gpx",
    val mediaType: String = "application/gpx+xml",
    val sourceKind: String = "user_import",
)

@Entity(tableName = "track_summaries",
    foreignKeys = [ForeignKey(entity = AssetRow::class, parentColumns = ["id"], childColumns = ["assetId"], onDelete = ForeignKey.NO_ACTION)],
    indices = [Index("assetId"), Index(value = ["id", "assetId"], unique = true)])
data class SummaryRow(@PrimaryKey val id: String, val assetId: String, val payloadJson: String, val computedAtMs: Long)

@Entity(tableName = "activities", foreignKeys = [
    ForeignKey(entity = AssetRow::class, parentColumns = ["id"], childColumns = ["assetId"], onDelete = ForeignKey.NO_ACTION),
    ForeignKey(entity = SummaryRow::class, parentColumns = ["id", "assetId"], childColumns = ["summaryId", "assetId"], onDelete = ForeignKey.NO_ACTION),
], indices = [Index("assetId"), Index(value = ["summaryId", "assetId"])])
data class ActivityRow(
    @PrimaryKey val id: String,
    val assetId: String,
    val summaryId: String,
    val dateLocal: String,
    val dateSource: String,
    val timePrecision: String,
    val timezoneId: String?,
    val startedAtMs: Long?,
    val endedAtMs: Long?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val revision: Long = 1,
    val title: String? = null,
    val notes: String? = null,
    val archivedAtMs: Long? = null,
    val origin: String = "gpx_import",
    val state: String = "completed",
)

@Entity(tableName = "activity_photos", foreignKeys = [
    ForeignKey(entity = ActivityRow::class, parentColumns = ["id"], childColumns = ["activityId"],
        onDelete = ForeignKey.NO_ACTION),
], indices = [Index(value = ["activityId", "createdAtMs"]), Index(value = ["relativePath"], unique = true)])
data class ActivityPhotoRow(
    @PrimaryKey val id: String,
    val activityId: String,
    val relativePath: String,
    val mimeType: String,
    val byteSize: Long,
    val sha256: String,
    val createdAtMs: Long,
    val caption: String? = null,
    @ColumnInfo(defaultValue = "0") val sortOrder: Long = 0,
)

@Entity(tableName = "import_receipts", foreignKeys = [
    ForeignKey(entity = ActivityRow::class, parentColumns = ["id"], childColumns = ["activityId"], onDelete = ForeignKey.NO_ACTION),
], indices = [Index("activityId")])
data class ReceiptRow(@PrimaryKey val operationId: String, val contentKey: String, val activityId: String,
    val createdAtMs: Long, val state: String = "committed")

/** Durable intent written before rename; replay uses these same identities and snapshot. */
@Entity(tableName = "pending_imports", indices = [Index(value = ["contentKey"], unique = true)])
data class PendingRow(
    @PrimaryKey val operationId: String,
    val assetId: String,
    val contentKey: String,
    val sha256: String,
    val byteSize: Long,
    val originalName: String?,
    val summaryJson: String,
    val dateLocal: String,
    val dateSource: String,
    val timePrecision: String,
    val timezoneId: String?,
    val startedAtMs: Long?,
    val endedAtMs: Long?,
    val createdAtMs: Long,
)

@Dao
interface ImportDao {
    @Query("SELECT * FROM import_receipts WHERE operationId=:id") fun receipt(id: String): ReceiptRow?
    @Query("SELECT * FROM pending_imports WHERE operationId=:id") fun pending(id: String): PendingRow?
    @Query("SELECT * FROM pending_imports WHERE contentKey=:key") fun pendingContent(key: String): PendingRow?
    @Query("SELECT * FROM pending_imports WHERE assetId=:id LIMIT 1") fun pendingAsset(id: String): PendingRow?
    @Query("SELECT * FROM pending_imports ORDER BY createdAtMs") fun pendingImports(): List<PendingRow>
    @Query("SELECT * FROM track_assets WHERE contentKey=:key") fun assetByContent(key: String): AssetRow?
    @Query("SELECT * FROM track_assets WHERE id=:id") fun asset(id: String): AssetRow
    @Query("SELECT * FROM track_assets") fun assets(): List<AssetRow>
    @Query("SELECT * FROM track_summaries WHERE id=:id") fun summary(id: String): SummaryRow
    @Query("SELECT * FROM activities WHERE id=:id") fun activity(id: String): ActivityRow
    @Query("SELECT * FROM activities WHERE id=:id LIMIT 1") fun activityOrNull(id: String): ActivityRow?
    @Query("SELECT * FROM activities WHERE assetId=:id ORDER BY createdAtMs LIMIT 1") fun activityForAsset(id: String): ActivityRow?
    @Query("SELECT * FROM activities ORDER BY createdAtMs DESC, id") fun activities(): List<ActivityRow>
    @Query("UPDATE activities SET notes=:notes, updatedAtMs=:at, revision=revision+1 WHERE id=:id AND revision=:revision")
    fun updateNotes(id: String, revision: Long, notes: String?, at: Long): Int
    @Query("UPDATE activities SET title=:title, updatedAtMs=:at, revision=revision+1 WHERE id=:id AND revision=:revision")
    fun updateTitle(id: String, revision: Long, title: String?, at: Long): Int
    @Query("UPDATE track_assets SET state=:state, verifiedAtMs=:at WHERE id=:id") fun markAsset(id: String, state: String, at: Long)
    @Insert fun insertAsset(row: AssetRow)
    @Query("SELECT * FROM track_assets WHERE id=:id LIMIT 1") fun assetOrNull(id: String): AssetRow?
    @Query("SELECT * FROM track_assets WHERE relativePath=:path LIMIT 1") fun assetByRelativePath(path: String): AssetRow?
    @Insert fun insertSummary(row: SummaryRow)
    @Query("SELECT * FROM track_summaries WHERE id=:id LIMIT 1") fun summaryOrNull(id: String): SummaryRow?
    @Insert fun insertActivity(row: ActivityRow)
    @Insert fun insertActivityPhoto(row: ActivityPhotoRow)
    @Query("SELECT * FROM activity_photos WHERE activityId=:activityId ORDER BY sortOrder, createdAtMs, id")
    fun activityPhotos(activityId: String): List<ActivityPhotoRow>
    @Query("UPDATE activity_photos SET caption=:caption WHERE id=:id AND activityId=:activityId AND caption IS :expectedCaption")
    fun updatePhotoCaption(activityId: String, id: String, expectedCaption: String?, caption: String?): Int
    @Query("UPDATE activity_photos SET sortOrder=:sortOrder WHERE id=:id AND activityId=:activityId")
    fun updatePhotoOrder(activityId: String, id: String, sortOrder: Long): Int
    @Query("SELECT * FROM activity_photos WHERE id=:id LIMIT 1") fun activityPhoto(id: String): ActivityPhotoRow?
    @Query("SELECT * FROM activity_photos WHERE relativePath=:path LIMIT 1") fun activityPhotoByRelativePath(path: String): ActivityPhotoRow?
    @Insert fun insertReceipt(row: ReceiptRow)
    @Insert fun insertPending(row: PendingRow)
    @Query("DELETE FROM pending_imports WHERE operationId=:id") fun removePending(id: String)

    @Query("DELETE FROM activity_photos WHERE id=:id AND activityId=:activityId")
    fun deleteActivityPhoto(activityId: String, id: String): Int
    @Query("DELETE FROM activity_photos WHERE activityId=:id") fun deleteActivityPhotos(id: String)
    @Query("DELETE FROM import_receipts WHERE activityId=:id") fun deleteActivityReceipts(id: String)
    @Query("DELETE FROM activities WHERE id=:id AND revision=:revision AND state='completed'")
    fun deleteCompletedActivity(id: String, revision: Long): Int
    @Query("SELECT COUNT(*) FROM activities WHERE summaryId=:id") fun summaryReferenceCount(id: String): Int
    @Query("SELECT COUNT(*) FROM activities WHERE assetId=:id") fun assetReferenceCount(id: String): Int
    @Query("DELETE FROM track_summaries WHERE id=:id") fun deleteSummary(id: String)
    @Query("DELETE FROM track_summaries WHERE assetId=:id") fun deleteAssetSummaries(id: String)
    @Query("DELETE FROM track_assets WHERE id=:id") fun deleteAsset(id: String)
    @Query("SELECT * FROM active_sessions WHERE id=:activityId OR finalAssetId=:assetId OR finalRelativePath=:path OR workingGpxRelativePath=:path")
    fun deletionSessions(activityId: String, assetId: String, path: String): List<ActiveSessionRow>
    @Query("DELETE FROM active_sessions WHERE id=:id AND revision=:revision AND state='completed' AND activeSlot IS NULL")
    fun deleteCompletedSession(id: String, revision: Long): Int
    @Query("""SELECT (SELECT COUNT(*) FROM track_assets WHERE relativePath=:path) +
        (SELECT COUNT(*) FROM activity_photos WHERE relativePath=:path) +
        (SELECT COUNT(*) FROM pending_imports WHERE 'tracks/imported/' || assetId || '.gpx'=:path OR 'tracks/recorded/' || assetId || '.gpx'=:path) +
        (SELECT COUNT(*) FROM active_sessions WHERE journalRelativePath=:path OR finalRelativePath=:path OR workingGpxRelativePath=:path)""")
    fun privatePathReferenceCount(path: String): Int

}

@Database(entities = [AssetRow::class, SummaryRow::class, ActivityRow::class, ReceiptRow::class, PendingRow::class,
    ActiveSessionRow::class, ActivityPhotoRow::class, PersonalRouteRow::class,
    ActivityRouteSnapshotRow::class], version = 5, exportSchema = true)
abstract class ImportDatabase : RoomDatabase() {
    abstract fun imports(): ImportDao
    abstract fun sessions(): ActiveSessionDao
    abstract fun personalRoutes(): PersonalRouteDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS `active_sessions` (
                    `id` TEXT NOT NULL, `activeSlot` TEXT, `state` TEXT NOT NULL,
                    `journalRelativePath` TEXT NOT NULL, `workingGpxRelativePath` TEXT,
                    `finalAssetId` TEXT, `finalRelativePath` TEXT,
                    `startedAtMs` INTEGER NOT NULL, `lastStateAtMs` INTEGER NOT NULL,
                    `lastCheckpointAtMs` INTEGER, `durableSequence` INTEGER NOT NULL,
                    `durablePointCount` INTEGER NOT NULL, `currentSegmentNo` INTEGER NOT NULL,
                    `journalFormatVersion` TEXT NOT NULL, `recoveryReason` TEXT, `failureCode` TEXT,
                    `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL,
                    `revision` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_active_sessions_activeSlot` ON `active_sessions` (`activeSlot`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_active_sessions_journalRelativePath` ON `active_sessions` (`journalRelativePath`)")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS `activity_photos` (
                    `id` TEXT NOT NULL, `activityId` TEXT NOT NULL, `relativePath` TEXT NOT NULL,
                    `mimeType` TEXT NOT NULL, `byteSize` INTEGER NOT NULL, `sha256` TEXT NOT NULL,
                    `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`id`),
                    FOREIGN KEY(`activityId`) REFERENCES `activities`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION
                )""")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_activity_photos_relativePath` ON `activity_photos` (`relativePath`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_activity_photos_activityId_createdAtMs` ON `activity_photos` (`activityId`, `createdAtMs`)")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `activity_photos` ADD COLUMN `caption` TEXT")
                db.execSQL("ALTER TABLE `activity_photos` ADD COLUMN `sortOrder` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS `personal_routes` (
                    `id` TEXT NOT NULL, `title` TEXT NOT NULL, `revision` INTEGER NOT NULL,
                    `gpxBytes` BLOB NOT NULL, `sha256` TEXT NOT NULL,
                    `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL,
                    `sourceRouteId` TEXT, `sourceVersionId` TEXT, `sourceSha256` TEXT,
                    `downloadedAtMs` INTEGER, PRIMARY KEY(`id`))""")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_personal_routes_sourceRouteId_sourceVersionId` ON `personal_routes` (`sourceRouteId`, `sourceVersionId`)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS `activity_route_snapshots` (
                    `sessionId` TEXT NOT NULL, `referenceState` TEXT NOT NULL, `capturedAtMs` INTEGER NOT NULL,
                    `routeId` TEXT, `title` TEXT, `localRevision` INTEGER, `gpxBytes` BLOB,
                    `sha256` TEXT, `sourceRouteId` TEXT, `sourceVersionId` TEXT, `sourceSha256` TEXT,
                    PRIMARY KEY(`sessionId`))""")
            }
        }

        fun open(context: Context): ImportDatabase = Room.databaseBuilder(context.applicationContext,
            ImportDatabase::class.java, "shanji.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5).build() // Never destructive migration.
    }
}
