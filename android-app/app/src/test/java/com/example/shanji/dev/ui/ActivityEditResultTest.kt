package com.example.shanji.dev.ui

import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.CoordinateSystem
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ActivityEditResultTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun titleSurvivesRefreshFailure() = editThenRefreshFailure(title = true)
    @Test fun notesSurviveRefreshFailure() = editThenRefreshFailure(title = false)

    private fun editThenRefreshFailure(title: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val databaseFile = File(temp.root, "edit.db")
        fun open() = Room.databaseBuilder(context, ImportDatabase::class.java, databaseFile.absolutePath)
            .allowMainThreadQueries().build()
        val root = temp.newFolder("private")
        val clock = Clock.fixed(Instant.parse("2026-10-02T00:00:00Z"), ZoneOffset.UTC)
        val files = PrivateTrackFiles(root, syncDirectory = {})
        var db = open()
        try {
            val repo = GpxRepository(db, files, clock, ZoneOffset.UTC)
            val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("normal_multitrack_multisegment.gpx"))
                .use { it.readBytes() }
            repo.importGpx(UUID.randomUUID().toString(), { bytes.inputStream() }, "original.gpx", CoordinateSystem.WGS84)
            val saved = repo.history().single()
            val originalBytes = checkNotNull(files.storedFile(saved.asset)).readBytes()
            val state = ImportScreenState(loading = false, busy = true, activities = listOf(saved), selectedId = saved.activity.id)
            val titleDraft = "  标题草稿  "
            val notesDraft = "备注草稿\n第二行"
            var commits = 0
            val result = performActivityEdit({
                commits++
                if (title) repo.saveTitleWithReceipt(saved.activity.id, saved.activity.revision, titleDraft)
                else repo.saveNotesWithReceipt(saved.activity.id, saved.activity.revision, notesDraft)
            }, { throw IOException("injected list read failure") })
            assertEquals(1, commits)
            assertTrue(result.history.isFailure)
            val receipt = checkNotNull(result.receipt)
            assertEquals(db.imports().activity(saved.activity.id), receipt)
            val applied = applyActivityEditResult(state, result, "已保存", "版本冲突")
            assertFalse(applied.busy)
            assertEquals("已保存", applied.message)
            assertTrue(applied.error.orEmpty().contains("已保存"))
            assertFalse(applied.error.orEmpty().contains("原内容未"))
            assertEquals(receipt, applied.activities.single().activity)
            assertEquals(saved.asset, applied.activities.single().asset)
            assertEquals(saved.summary, applied.activities.single().summary)
            val draft = ActivityEditDraft(titleDraft, notesDraft, "", "")
                .reconcile(receipt.title.orEmpty(), receipt.notes.orEmpty())
            assertEquals(!title, draft.titleChanged)
            assertEquals(title, draft.notesChanged)
            assertEquals(notesDraft, draft.notes)
            assertArrayEquals(originalBytes, checkNotNull(files.storedFile(saved.asset)).readBytes())
            db.close()
            db = open()
            assertEquals(receipt, db.imports().activity(saved.activity.id))
            assertArrayEquals(originalBytes, checkNotNull(files.storedFile(saved.asset)).readBytes())
            assertEquals(receipt, GpxRepository(db, files, clock, ZoneOffset.UTC).history().single().activity)
        } finally { db.close() }
    }

    @Test fun conflictAndFailedRefreshCannotClaimSave() {
        val result = performActivityEdit({ null }, { throw IOException("list unavailable") })
        val state = applyActivityEditResult(ImportScreenState(busy = true), result, "已保存", "版本冲突")
        assertNull(state.message)
        assertEquals("版本冲突", state.error)
        assertFalse(state.busy)
    }

    @Test fun commitFailureDoesNotAttemptRefresh() {
        var refreshed = false
        assertThrows(IOException::class.java) {
            performActivityEdit({ throw IOException("commit unavailable") }, { refreshed = true; emptyList() })
        }
        assertFalse(refreshed)
    }
}
