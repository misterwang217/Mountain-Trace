package com.example.shanji.dev.ui

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.example.shanji.dev.data.ImportDatabase
import com.example.shanji.dev.data.PersonalRouteRepository
import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.data.PrivateTrackFiles
import com.example.shanji.dev.data.SavedActivity
import com.example.shanji.dev.domain.track.sha256
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal const val PERSONAL_ROUTE_MAX_BYTES = com.example.shanji.dev.data.PERSONAL_ROUTE_GPX_MAX_BYTES

internal fun readPersonalRouteBytes(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(output.size() + count <= PERSONAL_ROUTE_MAX_BYTES) { "GPX exceeds route import limit" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

internal fun checkedPersonalRouteSourceBytes(input: InputStream, byteSize: Long, expectedHash: String): ByteArray {
    require(byteSize in 1..PERSONAL_ROUTE_MAX_BYTES.toLong())
    val bytes = readPersonalRouteBytes(input)
    check(bytes.size.toLong() == byteSize && sha256(bytes) == expectedHash) { "Activity GPX integrity mismatch" }
    return bytes
}

data class PersonalRouteDetailState(
    val route: PersonalRouteRow,
    val loading: Boolean = true,
    val preview: VerifiedRoutePreview? = null,
    val error: String? = null,
    val invalidated: Boolean = false,
    val renameDraft: String? = null,
    val renaming: Boolean = false,
    val renameError: String? = null,
)

/** Uses the same requests in the UI and tests, including IO completion ordering. */
internal class PersonalRouteDetailController(
    private val read: (String) -> PersonalRouteRow?,
    private val load: (PersonalRouteRow) -> VerifiedRoutePreview,
    private val worker: Executor,
    private val post: (() -> Unit) -> Unit,
    private val changed: (PersonalRouteDetailState?) -> Unit,
    private val renameRoute: (PersonalRouteRow, String) -> PersonalRouteRow = { _, _ -> error("Unavailable") },
    private val renamed: () -> Unit = {},
) {
    private var generation = 0L
    private var current: PersonalRouteDetailState? = null

    fun open(expected: PersonalRouteRow) {
        val request = ++generation
        update(PersonalRouteDetailState(expected))
        worker.execute {
            val result = runCatching {
                val row = checkNotNull(read(expected.id))
                check(same(row, expected)) { "Route revision changed" }
                val preview = load(row)
                check(preview.sha256 == row.sha256)
                check(read(expected.id)?.let { same(it, row) } == true) { "Route changed during preview" }
                preview
            }
            post {
                if (request != generation || current == null) return@post
                update(result.fold(
                    onSuccess = { PersonalRouteDetailState(expected, loading = false, preview = it) },
                    onFailure = { PersonalRouteDetailState(expected, loading = false,
                        error = "无法读取路线，文件可能损坏、已删除或版本已变化。请重试，或返回路线库刷新。") },
                ))
            }
        }
    }

    fun editName(value: String) {
        val detail = current ?: return
        if (!detail.renaming && !detail.invalidated && !detail.loading)
            update(detail.copy(renameDraft = value, renameError = null))
    }

    fun cancelName() {
        val detail = current ?: return
        if (!detail.renaming && !detail.invalidated && !detail.loading)
            update(detail.copy(renameDraft = null, renameError = null))
    }

    fun saveName() {
        val detail = current ?: return
        if (detail.renaming || detail.invalidated || detail.loading) return
        val name = detail.renameDraft?.trim() ?: return
        if (name.isEmpty() || name.length > 120) {
            update(detail.copy(renameError = "名称须为 1 至 120 个字符。")); return
        }
        val request = ++generation
        update(detail.copy(renaming = true, renameError = null))
        worker.execute {
            val result = runCatching { renameRoute(detail.route, name) }
            post {
                if (result.isSuccess) renamed()
                if (request != generation || current == null) return@post
                update(result.fold(
                    onSuccess = { detail.copy(route = it, renameDraft = null, renaming = false) },
                    onFailure = { detail.copy(renaming = false, renameError = "改名失败，草稿已保留；路线可能已变化，请返回刷新。") }))
            }
        }
    }

    fun close() { generation++; update(null) }

    fun updateRoutes(rows: List<PersonalRouteRow>) {
        val detail = current ?: return
        if (rows.none { same(it, detail.route) }) {
            generation++
            update(detail.copy(loading = false, preview = null, invalidated = true,
                error = "此路线已删除或发生变化。请返回路线库重新打开当前版本。"))
        }
    }

    private fun update(value: PersonalRouteDetailState?) { current = value; changed(value) }
    private fun same(a: PersonalRouteRow, b: PersonalRouteRow): Boolean =
        a.copy(gpxBytes = EMPTY) == b.copy(gpxBytes = EMPTY) && a.gpxBytes.contentEquals(b.gpxBytes)
    private companion object { val EMPTY = byteArrayOf() }
}

data class PersonalRouteUiState(
    val loading: Boolean = true,
    val busy: Boolean = false,
    val routes: List<PersonalRouteRow> = emptyList(),
    val selected: PersonalRouteRow? = null,
    val message: String? = null,
    val error: String? = null,
    val detail: PersonalRouteDetailState? = null,
    val searchQuery: String = "",
    val sort: PersonalRouteSort = PersonalRouteSort.RECENTLY_UPDATED,
    val sourceFilter: PersonalRouteSourceFilter = PersonalRouteSourceFilter.ALL,
    val onlyDuplicateFiles: Boolean = false,
    val backupSelectedIds: Set<String> = emptySet(),
) {
    val visibleRoutes: List<PersonalRouteRow>
        get() = matchingRoutes(if (onlyDuplicateFiles) duplicatePersonalRouteIds(routes) else emptySet())

    /** The page can reuse duplicate IDs derived from this same route list across query changes. */
    internal fun matchingRoutes(duplicateIds: Set<String>): List<PersonalRouteRow> {
        val contentRoutes = if (onlyDuplicateFiles) routes.filter { it.id in duplicateIds } else routes
        val sourceRoutes = filterPersonalRoutes(contentRoutes, sourceFilter)
        val query = searchQuery.trim()
        return sortPersonalRoutes(if (query.isEmpty()) sourceRoutes else
            sourceRoutes.filter { it.title.contains(query, ignoreCase = true) }, sort)
    }
}

/** Selection applies to a future explicit start; it never starts location or navigation. */
class PersonalRouteViewModel(application: Application) : AndroidViewModel(application) {
    var state by mutableStateOf(PersonalRouteUiState())
        private set
    internal var exportState by mutableStateOf(PersonalRouteExportState())
        private set
    internal var replaceState by mutableStateOf(PersonalRouteReplaceState())
        private set
    private var singleImportState by mutableStateOf(PersonalRouteImportState())
    internal var batchImportState by mutableStateOf(PersonalRouteBatchImportState())
        private set
    internal val importState: PersonalRouteImportState
        get() = if (batchImportState.active) batchImportState.current.copy(queuePending = true) else singleImportState
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val database by lazy { ImportDatabase.open(getApplication()) }
    private val repository by lazy { PersonalRouteRepository(database) }
    private val detailController by lazy {
        PersonalRouteDetailController({ repository.get(it) }, VerifiedRoutePreviewLoader::personal,
            worker, { task -> main.post { task() } }, { detail ->
                if (!closed.get()) state = state.copy(detail = detail)
            }, { row, name -> repository.rename(row, name) }, { refresh() })
    }

    private val exportController by lazy {
        PersonalRouteExportController(repository::exportBytes, worker,
            { task -> main.post { task() } }, { if (!closed.get()) exportState = it })
    }
    private val replaceController by lazy {
        PersonalRouteReplaceController(repository::exportBytes, repository::replace, worker,
            { task -> main.post { task() } }, { if (!closed.get()) replaceState = it }, { refresh() })
    }
    private val importController by lazy {
        PersonalRouteImportController({ bytes, name -> repository.importValidatedGpx(bytes, name) }, worker,
            { task -> main.post { task() } }, { if (!closed.get()) singleImportState = it }, { refresh() })
    }
    private val batchImportController by lazy {
        PersonalRouteBatchImportController({ bytes, name -> repository.importValidatedGpx(bytes, name) }, worker,
            { task -> main.post { task() } }, { if (!closed.get()) batchImportState = it }, { refresh() })
    }
    fun prepareRouteImport(launch: () -> Unit) {
        if (closed.get() || state.loading || state.busy || state.detail != null || importState.locked) return
        batchImportController.close()
        importController.begin(launch)
    }
    fun prepareRouteBatchImport(launch: () -> Unit) {
        if (closed.get() || state.loading || state.busy || state.detail != null || importState.locked) return
        importController.close()
        batchImportController.begin(launch)
    }
    fun importGpxFiles(uris: List<Uri>) = batchImportController.destination(
        uris.takeIf { it.isNotEmpty() }?.map { source -> { readRouteImportSource(source) } })
    fun editImportName(value: String) {
        if (batchImportState.active) batchImportController.editName(value) else importController.editName(value)
    }
    fun confirmRouteImport() {
        if (!state.busy) {
            if (batchImportState.active) batchImportController.confirm() else importController.confirm()
        }
    }
    fun nextBatchImport() { if (!state.busy) batchImportController.next() }
    fun skipBatchImport() { if (!state.busy) batchImportController.skip() }
    fun cancelRouteImport() { importController.close(); batchImportController.close() }
    fun prepareRouteReplacement(launch: () -> Unit) {
        val detail = state.detail ?: return
        if (detail.loading || detail.invalidated || detail.renaming || state.busy || exportState.busy) return
        replaceController.begin(detail.route, launch)
    }
    fun routeReplacementSource(uri: Uri?) = replaceController.destination(uri?.let { source -> {
        checkNotNull(getApplication<Application>().contentResolver.openInputStream(source)).use(::readPersonalRouteBytes)
    } })
    fun confirmRouteReplacement() = replaceController.confirm()
    fun cancelRouteReplacement() = replaceController.close()
    fun prepareRouteExport(ready: (String) -> Unit) {
        val detail = state.detail ?: return
        if (detail.loading || detail.invalidated || detail.renaming || state.busy || replaceState.locked) return
        exportController.prepare(detail.route, ready)
    }
    fun routeExportDestination(uri: Uri?) {
        exportController.destination(if (uri == null) null else { bytes ->
            check(isSafeExportDestination(uri, getApplication<Application>().packageName))
            saveVerifiedOriginalGpx({ bytes.inputStream() },
                { getApplication<Application>().contentResolver.openOutputStream(uri, "wt") },
                bytes.size.toLong(), sha256(bytes))
            Unit
        })
    }
    fun cancelRouteExport() = exportController.close()
    fun routeExportPickerFailed() { exportController.destination(null) }

    init { refresh() }

    fun toggleBackupSelection(id: String) {
        if (!closed.get() && !state.loading && !state.busy && !importState.locked)
            state = state.withBackupSelectionToggled(id)
    }

    fun selectVisibleForBackup() {
        if (!closed.get() && !state.loading && !state.busy && !importState.locked)
            state = state.withVisibleRoutesSelectedForBackup()
    }

    fun clearBackupSelection() {
        if (!closed.get() && !state.loading && !state.busy && !importState.locked)
            state = state.withBackupSelectionCleared()
    }

    fun setSearchQuery(value: String) {
        if (!closed.get()) state = state.copy(searchQuery = value)
    }

    fun setSourceFilter(value: PersonalRouteSourceFilter) {
        if (!closed.get()) state = state.copy(sourceFilter = value)
    }

    fun setOnlyDuplicateFiles(value: Boolean) {
        if (!closed.get()) state = state.copy(onlyDuplicateFiles = value)
    }

    internal fun importMatchingCopies(): List<PersonalRouteRow> =
        if (batchImportState.active) batchImportController.matchingCopies(state.routes) else importController.matchingCopies(state.routes)

    fun clearRouteFilters() {
        if (!closed.get()) state = state.copy(searchQuery = "", sourceFilter = PersonalRouteSourceFilter.ALL, onlyDuplicateFiles = false)
    }

    fun setSort(value: PersonalRouteSort) {
        if (!closed.get()) state = state.copy(sort = value)
    }

    fun refresh() = runTask("路线读取失败，请重试。") { repository.list() to null }

    fun pickerFailed() {
        if (!closed.get()) state = state.copy(error = "无法打开文件选择器，请稍后重试。")
    }

    fun importGpx(uri: Uri?) = importController.destination(uri?.let { source -> { readRouteImportSource(source) } })

    private fun readRouteImportSource(source: Uri): Pair<String?, ByteArray> {
        val resolver = getApplication<Application>().contentResolver
        val displayName = resolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
        val bytes = checkNotNull(resolver.openInputStream(source)).use(::readPersonalRouteBytes)
        return displayName to bytes
    }

    fun copyFromActivity(saved: SavedActivity) {
        runTask("另存失败，活动可能已变化或 GPX 不完整；请刷新后重试。仅支持 1 MiB 以内的 WGS84 GPX。") {
            val dao = database.imports()
            fun checkIdentity() {
                check(dao.activityOrNull(saved.activity.id) == saved.activity) { "Activity changed" }
                check(saved.activity.assetId == saved.asset.id)
                val asset = checkNotNull(dao.assetOrNull(saved.asset.id))
                check(asset.copy(verifiedAtMs = saved.asset.verifiedAtMs) == saved.asset) { "Asset changed" }
                check(asset.state == "ready" && asset.coordinateSystem == "WGS84" && asset.mediaType == "application/gpx+xml")
                require(asset.byteSize in 1..PERSONAL_ROUTE_MAX_BYTES.toLong())
            }
            checkIdentity()
            val file = checkNotNull(PrivateTrackFiles(getApplication<Application>().filesDir).storedFile(saved.asset))
            check(file.isFile && file.length() == saved.asset.byteSize)
            val bytes = file.inputStream().use { checkedPersonalRouteSourceBytes(it, saved.asset.byteSize, saved.asset.sha256) }
            val title = (saved.activity.title?.trim()?.takeIf(String::isNotEmpty)
                ?: saved.asset.originalName?.substringBeforeLast('.')?.trim()?.takeIf(String::isNotEmpty)
                ?: "活动路线副本").take(120)
            database.runInTransaction {
                checkIdentity()
                repository.importValidatedGpx(bytes, title)
            }
            repository.list() to "已另存到个人路线库；原活动、原 GPX 和活动次数保持。"
        }
    }

    fun select(id: String, revision: Long) {
        if (state.loading || state.busy || closed.get()) return
        val route = state.routes.firstOrNull { it.id == id && it.revision == revision } ?: return
        state = state.copy(selected = route, error = null, message = "已选作下次新记录的参考路线。")
    }

    fun clearSelection() {
        if (closed.get()) return
        state = state.copy(selected = null, message = "下次新记录不关联参考路线。")
    }

    fun openDetail(id: String, revision: Long) {
        if (closed.get() || state.loading || state.busy) return
        val route = state.routes.firstOrNull { it.id == id && it.revision == revision } ?: return
        cancelRouteImport()
        exportController.close()
        replaceController.close()
        detailController.open(route)
    }

    fun retryDetail() {
        if (closed.get() || state.busy || replaceState.locked || exportState.busy) return
        val detail = state.detail?.takeUnless { it.invalidated } ?: return
        detailController.open(detail.route)
    }

    fun editRouteName(value: String) { if (!exportState.busy && !replaceState.locked) detailController.editName(value) }
    fun cancelRouteName() { if (!exportState.busy && !replaceState.locked) detailController.cancelName() }
    fun saveRouteName() { if (!exportState.busy && !replaceState.locked) detailController.saveName() }
    fun closeDetail() { exportController.close(); replaceController.close(); detailController.close() }

    fun delete(expected: PersonalRouteRow) {
        runTask("删除失败，路线可能已变化；请刷新后重试。") {
            repository.delete(expected)
            repository.list() to "路线已删除；已有活动参考快照保留。"
        }
    }

    private fun runTask(error: String, action: () -> Pair<List<PersonalRouteRow>, String?>) {
        if (closed.get() || state.busy) return
        state = state.copy(busy = true, error = null, message = null)
        worker.execute {
            val result = runCatching(action)
            main.post {
                if (closed.get()) return@post
                result.fold(onSuccess = { (rows, message) ->
                    val previous = state.selected
                    val selected = previous?.let { old -> rows.firstOrNull {
                        it.id == old.id && it.revision == old.revision && it.sha256 == old.sha256
                    } }
                    state = state.copy(loading = false, busy = false, routes = rows,
                        backupSelectedIds = prunePersonalRouteBackupSelection(state.backupSelectedIds, rows),
                        selected = selected, error = null, message = message)
                    detailController.updateRoutes(rows)
                }, onFailure = {
                    state = state.copy(loading = false, busy = false, error = error)
                })
            }
        }
    }

    override fun onCleared() {
        closed.set(true)
        cancelRouteImport()
        exportController.close()
        replaceController.close()
        detailController.close()
        worker.execute { database.close() }
        worker.shutdown()
        super.onCleared()
    }
}
