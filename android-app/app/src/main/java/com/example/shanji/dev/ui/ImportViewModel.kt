package com.example.shanji.dev.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.domain.track.TrackOutline
import com.example.shanji.dev.domain.track.TrackOutlineBuilder
import com.example.shanji.dev.export.GpxExportShare
import com.example.shanji.dev.navigation.savedRouteReference
import java.util.UUID
import java.security.MessageDigest
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class ImportScreenState(
    val loading: Boolean = true,
    val busy: Boolean = false,
    val cancellable: Boolean = false,
    val progress: String = "读取本地档案…",
    val message: String? = null,
    val error: String? = null,
    val archiveRestoreCleanupPending: Boolean = false,
    val archiveExportCleanupPending: Boolean = false,
    val recoveryWarning: String? = null,
    val activities: List<SavedActivity> = emptyList(),
    val selectedId: String? = null,
    val photoPreviews: List<ActivityPhotoPreview> = emptyList(),
    val loadingPhotos: Boolean = false,
    val photoLoadFailed: Boolean = false,
    val photoCaptionSavedId: String? = null,
    val coverRevisions: Map<String, Long> = emptyMap(),
    val checkingGpxShare: Boolean = false,
    val gpxShareIntent: Intent? = null,
    val trackPreviewLoading: Boolean = false,
    val trackPreviewLoaded: Boolean = false,
    val trackOutline: TrackOutline? = null,
    val routeElevationAnalysis: RouteElevationAnalysis? = null,
    val elevationAnalysisMessage: String? = null,
    val trackPreviewMessage: String? = null,
    val pendingArchiveRequestId: String? = null,
    val pendingArchiveDisplayName: String? = null,
    val archiveRestorePreview: PersonalArchiveRestorePreview? = null,
    val duplicateCandidate: SavedActivity? = null,
    val duplicateSaveConfirmed: Boolean = false,
    val referenceSnapshot: ActivityRouteSnapshotRow? = null,
    val referenceSnapshotLoaded: Boolean = false,
    val referenceSnapshotError: Boolean = false,
)

data class ActivityPhotoPreview(val photoId: String, val thumbnail: ImageBitmap?, val caption: String? = null,
    val deletionIdentity: ActivityPhotoRow? = null)

internal object LocalImports {
    private var database: ImportDatabase? = null
    private var repository: GpxRepository? = null
    private var photoRepository: ActivityPhotoRepository? = null
    private var archiveRepository: PersonalArchiveRepository? = null
    private var archiveRestoreRepository: PersonalArchiveRestoreRepository? = null
    @Synchronized private fun database(app: Application): ImportDatabase = database ?: ImportDatabase.open(app).also { database = it }
    @Synchronized fun get(app: Application): GpxRepository = repository ?: GpxRepository(
        database(app), PrivateTrackFiles(app.filesDir)).also { repository = it }
    @Synchronized fun photos(app: Application): ActivityPhotoRepository = photoRepository ?: ActivityPhotoRepository(
        database(app), ActivityPhotoFiles(app.filesDir)).also { photoRepository = it }
    @Synchronized fun archives(app: Application): PersonalArchiveRepository = archiveRepository ?: PersonalArchiveRepository(
        database(app), PrivateTrackFiles(app.filesDir), ActivityPhotoFiles(app.filesDir), app.cacheDir).also { archiveRepository = it }
    @Synchronized fun restoreArchives(app: Application): PersonalArchiveRestoreRepository = archiveRestoreRepository ?:
        PersonalArchiveRestoreRepository(database(app), PrivateTrackFiles(app.filesDir), ActivityPhotoFiles(app.filesDir), app.cacheDir)
            .also { archiveRestoreRepository = it }
    @Synchronized fun routes(app: Application) = PersonalRouteRepository(database(app))
}

internal enum class ImportPhase { IDLE, PREPARING, CANCELLED, COMMITTING }

/** Coalesces duplicate history refreshes without treating the initial loading state as in-flight. */
internal class ImportRefreshGate {
    private val inFlight = AtomicBoolean(false)
    fun begin(busy: Boolean): Boolean = !busy && inFlight.compareAndSet(false, true)
    fun finish() { inFlight.set(false) }
}

/** Only one of cancellation and the durable commit can win this boundary. */
internal class ImportGate {
    private val phase = AtomicReference(ImportPhase.IDLE)
    fun begin() { check(phase.compareAndSet(ImportPhase.IDLE, ImportPhase.PREPARING)) }
    fun cancel(): Boolean = phase.compareAndSet(ImportPhase.PREPARING, ImportPhase.CANCELLED)
    fun checkCancelled() {
        if (phase.get() == ImportPhase.CANCELLED) throw CancellationException()
    }
    fun beginCommit() {
        if (!phase.compareAndSet(ImportPhase.PREPARING, ImportPhase.COMMITTING)) throw CancellationException()
    }
    fun finish() { phase.set(ImportPhase.IDLE) }
}

class ImportViewModel(application: Application) : AndroidViewModel(application) {
    var state by mutableStateOf(ImportScreenState())
        private set
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val gate = ImportGate()
    private val refreshGate = ImportRefreshGate()
    private val archiveGate = AtomicBoolean(false)
    private val archiveRestoreGate = AtomicBoolean(false)
    private val pendingArchive = AtomicReference<PendingPersonalArchive?>()
    private val pendingArchiveCleanup = AtomicReference<PendingArchiveCleanup?>()
    private val activeRestorePreview = AtomicReference<PersonalArchiveRestorePreview?>()
    private val restoreCleanupOutcome = AtomicReference<RestoreCleanupOutcome?>()
    private val closed = AtomicBoolean(false)
    private var detailSelectionGeneration = 0L
    private var duplicateSaveOperationId: String? = null
    private val repository by lazy { LocalImports.get(getApplication()) }
    private val photoRepository by lazy { LocalImports.photos(getApplication()) }
    internal var referenceExportState by mutableStateOf(PersonalRouteExportState())
        private set
    private val referenceExporter by lazy {
        VerifiedGpxExportController<ActivityRouteSnapshotRow>(
            { expected -> LocalImports.routes(getApplication()).exportReferenceBytes(expected) }, executor,
            { task -> main.post { task() } }, { if (!closed.get()) referenceExportState = it },
            { snapshot -> "reference-" + originalGpxDisplayName(snapshot.title, null, "") })
    }

    fun prepareReferenceExport(ready: (String) -> Unit) {
        if (closed.get() || state.busy || state.loading || referenceExportState.busy ||
            !state.referenceSnapshotLoaded || state.referenceSnapshotError) return
        val snapshot = state.referenceSnapshot ?: return
        if (snapshot.sessionId != state.selectedId || snapshot.referenceState != "referenced") return
        referenceExporter.prepare(snapshot.copy(gpxBytes = snapshot.gpxBytes?.copyOf()), ready)
    }

    fun referenceExportDestination(uri: Uri?) {
        referenceExporter.destination(uri?.let { destination -> { bytes ->
            val application = getApplication<Application>()
            check(isSafeExportDestination(destination, application.packageName))
            saveVerifiedOriginalGpx({ bytes.inputStream() },
                { application.contentResolver.openOutputStream(destination, "wt") }, bytes.size.toLong(), sha256(bytes))
            Unit
        } })
    }
    fun referenceExportPickerFailed() = referenceExporter.destination(null)
    fun cancelReferenceExport() = referenceExporter.close()


    init { refresh() }

    fun select(id: String?) {
        if (closed.get()) return
        cancelReferenceExport()
        val detailGeneration = ++detailSelectionGeneration
        val selected = id?.let { selectedId -> state.activities.firstOrNull { it.activity.id == selectedId } }
        state = state.copy(
            selectedId = id,
            photoPreviews = emptyList(),
            loadingPhotos = selected != null,
            photoLoadFailed = false,
            photoCaptionSavedId = null,
            checkingGpxShare = selected?.asset?.state == "ready",
            gpxShareIntent = null,
            trackPreviewLoading = selected != null,
            trackPreviewLoaded = false,
            trackOutline = null,
            routeElevationAnalysis = null,
            elevationAnalysisMessage = null,
            trackPreviewMessage = null,
            error = null,
            message = null,
            referenceSnapshot = null,
            referenceSnapshotLoaded = false,
            referenceSnapshotError = false,
        )
        if (id == null) return
        executor.execute {
            val reference = runCatching { LocalImports.routes(getApplication()).snapshot(id) }
            val previews = try { loadPhotoPreviews(id) } catch (_: Exception) { null }
            val shareIntent = selected?.takeIf { it.asset.state == "ready" }?.let { activity ->
                runCatching { GpxExportShare.createShareIntent(getApplication(), activity) }.getOrNull()
            }
            val trackPreview = selected?.let { runCatching { loadTrackPreview(it) }.getOrElse { failure ->
                TrackPreviewLoad(null, false, savedTrackReadFailureMessage(failure))
            } }
            update { current -> if (detailSelectionGeneration == detailGeneration && current.selectedId == id) current.copy(
                photoPreviews = previews.orEmpty(),
                referenceSnapshot = reference.getOrNull(),
                referenceSnapshotLoaded = true,
                referenceSnapshotError = reference.isFailure,
                loadingPhotos = false,
                photoLoadFailed = previews == null,
                checkingGpxShare = false,
                gpxShareIntent = shareIntent,
                trackPreviewLoading = false,
                trackPreviewLoaded = trackPreview?.loaded == true,
                trackOutline = trackPreview?.outline,
                routeElevationAnalysis = trackPreview?.elevationAnalysis,
                elevationAnalysisMessage = trackPreview?.elevationMessage,
                trackPreviewMessage = trackPreview?.message,
            ) else current }
        }
    }
    internal fun deleteActivity(target: ActivityDeletionTarget, currentSelectionId: String?) {
        if (closed.get() || state.busy || state.loading) return
        if (!deletionTargetMatches(target, currentSelectionId, state.activities)) {
            state = state.copy(error = "活动已变化，未执行删除；请重新选择后确认。", message = null)
            return
        }
        state = state.copy(busy = true, cancellable = false, progress = "正在删除活动…", error = null, message = null)
        executor.execute {
            try {
                when (val result = repository.deleteActivity(target.activityId, target.revision)) {
                    is ActivityDeletionResult.Deleted -> {
                        // Publish removal before refreshing; a failed refresh must never resurrect the deleted item.
                        update { current ->
                            if (current.selectedId == result.activityId) ++detailSelectionGeneration
                            activityDeletedState(current, result.activityId, current.activities, result.cleanupPending)
                                .copy(busy = true, progress = "正在刷新活动列表…")
                        }
                        val history = runCatching { repository.history() }.getOrNull()
                        update { activityDeletedState(it, result.activityId, history, result.cleanupPending) }
                    }
                    ActivityDeletionResult.ActivityNotFound -> {
                        update { current ->
                            if (current.selectedId == target.activityId) ++detailSelectionGeneration
                            activityAbsentState(current, target.activityId, current.activities)
                                .copy(busy = true, progress = "正在刷新活动列表…")
                        }
                        val history = runCatching { repository.history() }.getOrNull()
                        update { activityAbsentState(it, target.activityId, history) }
                    }
                    ActivityDeletionResult.ActivityChanged -> update { it.copy(busy = false, progress = "",
                        error = "活动已变化，未删除；请重新检查后再次确认。") }
                    ActivityDeletionResult.ActivityInUse -> update { it.copy(busy = false, progress = "",
                        error = "活动仍关联未完成的记录，暂时不能删除。") }
                }
            } catch (_: Exception) {
                update { it.copy(busy = false, progress = "", error = "删除结果无法确认，请重新检查本地档案；不要重复确认。") }
            }
        }
    }

    fun cancel() {
        if (closed.get()) return
        if (!state.cancellable) return
        state = if (gate.cancel()) state.copy(cancellable = false, progress = "正在取消导入…")
            else state.copy(cancellable = false, progress = "正在安全保存，请稍候…")
    }

    fun originalGpxPickerFailed() {
        if (closed.get()) return
        state = state.copy(error = "无法打开系统保存窗口，原 GPX 未导出。", message = null)
    }

    fun saveOriginalGpx(activityId: String?, destination: Uri?) {
        if (closed.get()) return
        if (destination == null) {
            state = state.copy(message = "已取消保存原 GPX，本机档案未更改。", error = null)
            return
        }
        val selected = state.activities.firstOrNull { it.activity.id == activityId }
        if (state.busy || state.loading || selected == null) return
        val application = getApplication<Application>()
        if (!isSafeOriginalGpxDestination(destination, application.packageName)) {
            state = state.copy(error = ORIGINAL_GPX_SAVE_FAILURE, message = null)
            return
        }
        state = state.copy(busy = true, cancellable = false, progress = "正在校验并保存原 GPX…", error = null, message = null)
        executor.execute {
            val succeeded = runCatching {
                val intent = GpxExportShare.createShareIntent(application, selected) ?: throw IOException("GPX_UNAVAILABLE")
                val sourceUri = intent.clipData?.getItemAt(0)?.uri ?: throw IOException("GPX_URI_UNAVAILABLE")
                val resolver = application.contentResolver
                saveVerifiedOriginalGpx(
                    { resolver.openInputStream(sourceUri) }, { resolver.openOutputStream(destination, "wt") },
                    selected.asset.byteSize, selected.asset.sha256,
                )
            }.isSuccess
            update { it.copy(busy = false, progress = "", error = if (succeeded) null else ORIGINAL_GPX_SAVE_FAILURE,
                message = if (succeeded) "原 GPX 已写入所选文件，字节数与内容哈希校验通过；本机原件未更改。" else null) }
        }
    }
    fun pickerCancelled() { if (closed.get()) return; state = state.copy(message = "未选择文件，没有新增活动。", error = null) }
    fun pickerFailed() { if (closed.get()) return; state = state.copy(error = "无法打开系统文件选择器，请稍后重试。") }

    fun cancelDuplicateImport() {
        if (closed.get()) return
        if (state.busy || state.loading) return
        val uncertainSave = duplicateSaveOperationId != null
        duplicateSaveOperationId = null
        state = state.copy(duplicateCandidate = null, duplicateSaveConfirmed = false,
            message = duplicateCancelMessage(uncertainSave), error = null)
    }

    fun openDuplicateActivity() {
        if (closed.get()) return
        if (state.busy || state.loading) return
        val id = state.duplicateCandidate?.activity?.id ?: return
        duplicateSaveOperationId = null
        state = state.copy(duplicateCandidate = null, duplicateSaveConfirmed = false)
        select(id)
        state = state.copy(message = "已打开已有活动。")
    }

    fun requestDuplicateSaveConfirmation() {
        if (closed.get()) return
        if (state.busy || state.loading || state.duplicateCandidate == null) return
        state = state.copy(duplicateSaveConfirmed = true, error = null, message = null)
    }

    fun returnToDuplicateChoices() {
        if (closed.get()) return
        if (!state.busy) state = state.copy(duplicateSaveConfirmed = false)
    }

    fun saveDuplicateAsNew() {
        if (closed.get()) return
        if (!duplicateSaveCanStart(state.duplicateCandidate?.asset?.state == "ready", state.busy, state.loading,
                state.duplicateSaveConfirmed)) return
        val candidate = state.duplicateCandidate ?: return
        val operationId = duplicateSaveOperationId ?: UUID.randomUUID().toString().also { duplicateSaveOperationId = it }
        state = state.copy(busy = true, cancellable = false, progress = "正在校验原件并另存活动…", error = null, message = null)
        executor.execute {
            try {
                val result = repository.saveDuplicateAsNew(operationId, candidate.activity.id)
                openImportedActivity(repository.history(), result.activityId, "已另存为新活动；两项活动都会计入统计。")
            } catch (failure: Exception) {
                update { it.copy(busy = false, progress = "", duplicateSaveConfirmed = false,
                    error = "未能确认另存结果，已有活动未被覆盖。请重新检查档案；本次确认后重试会复用同一请求，不会重复新增。") }
            }
        }
    }

    private fun openImportedActivity(history: List<SavedActivity>, id: String, message: String) {
        main.post {
            if (closed.get()) return@post
            duplicateSaveOperationId = null
            state = state.copy(busy = false, cancellable = false, progress = "", activities = history,
                duplicateCandidate = null, duplicateSaveConfirmed = false)
            select(id)
            state = state.copy(message = message)
        }
    }

    fun preparePersonalArchive() { prepareArchive(routesOnly = false) }
    fun prepareRouteLibraryArchive() { prepareArchive(routesOnly = true) }
    fun prepareSelectedRoutesArchive(routes: List<PersonalRouteRow>): Boolean =
        prepareArchive(routesOnly = true, selectedRoutes = routes)

    private fun prepareArchive(routesOnly: Boolean, selectedRoutes: List<PersonalRouteRow>? = null): Boolean {
        if (closed.get() || state.busy || state.loading || state.archiveExportCleanupPending || !archiveGate.compareAndSet(false, true)) return false
        val frozenSelection = selectedRoutes?.map { it.copy(gpxBytes = it.gpxBytes.copyOf()) }
        state = state.copy(
            busy = true,
            cancellable = false,
            progress = if (frozenSelection != null) "正在校验所选 ${frozenSelection.size} 条路线并生成档案包…" else if (routesOnly) "正在校验个人路线库并生成路线档案包…" else "正在校验活动、照片与路线并生成档案包…",
            message = null,
            error = null,
            pendingArchiveRequestId = null,
            pendingArchiveDisplayName = null,
        )
        executor.execute {
            try {
                val archives = LocalImports.archives(getApplication())
                val artifact = when {
                    frozenSelection != null -> archives.createSelectedRouteArchive(frozenSelection)
                    routesOnly -> archives.createRouteLibraryArchive()
                    else -> archives.createPersonalArchive()
                }
                val request = PendingPersonalArchive(UUID.randomUUID().toString(), artifact, routesOnly, frozenSelection?.size)
                pendingArchive.set(request)
                if (closed.get() && pendingArchive.compareAndSet(request, null)) {
                    runCatching { LocalImports.archives(getApplication()).deleteTemporaryArchive(artifact) }
                    archiveGate.set(false)
                    return@execute
                }
                update { it.copy(
                    busy = true,
                    progress = "请选择档案包的保存位置…",
                    pendingArchiveRequestId = request.requestId,
                    pendingArchiveDisplayName = artifact.displayName,
                ) }
            } catch (failure: Exception) {
                archiveGate.set(false)
                update { it.copy(
                    busy = false,
                    progress = "",
                    error = personalArchivePreparationErrorMessage(failure),
                    pendingArchiveRequestId = null,
                    pendingArchiveDisplayName = null,
                ) }
            }
        }
        return true
    }

    fun personalArchiveDestinationPicked(uri: Uri?) {
        if (closed.get()) return
        val request = pendingArchive.getAndSet(null) ?: return
        if (uri == null) {
            executor.execute {
                finishPersonalArchiveCleanup(PendingArchiveCleanup(request, "已取消，没有导出档案包。", null))
            }
            return
        }

        state = state.copy(
            progress = "正在复制档案包到所选位置…",
            pendingArchiveRequestId = null,
            pendingArchiveDisplayName = null,
        )
        executor.execute {
            var copySucceeded = false
            try {
                val application = getApplication<Application>()
                val resolver = application.contentResolver
                saveVerifiedPersonalArchive(uri, application.packageName,
                    { FileInputStream(request.artifact.file) }, { resolver.openOutputStream(uri, "wt") },
                    request.artifact.byteSize, request.artifact.sha256)
                copySucceeded = true
            } catch (_: Exception) {
                // A document provider may have created a partial file. Never call it a backup.
            } finally {
                finishPersonalArchiveCleanup(PendingArchiveCleanup(request,
                    if (copySucceeded) personalArchiveSuccessMessage(true, request.routesOnly, request.selectedRouteCount) else null,
                    if (copySucceeded) null else personalArchiveCopyFailureMessage(true)))
            }
        }
    }

    fun personalArchivePickerFailed() {
        if (closed.get()) return
        val request = pendingArchive.getAndSet(null) ?: return
        executor.execute {
            finishPersonalArchiveCleanup(PendingArchiveCleanup(request, null, "无法打开系统保存窗口，档案包未导出。"))
        }
    }

    fun retryPersonalArchiveCleanup() {
        if (closed.get() || state.busy || state.loading) return
        val cleanup = pendingArchiveCleanup.getAndSet(null) ?: return
        state = state.copy(busy = true, progress = "正在清理临时档案文件…")
        executor.execute { finishPersonalArchiveCleanup(cleanup) }
    }

    private fun finishPersonalArchiveCleanup(cleanup: PendingArchiveCleanup) {
        val cleaned = runCatching {
            LocalImports.archives(getApplication()).deleteTemporaryArchive(cleanup.request.artifact)
        }.getOrDefault(false)
        if (!cleaned) {
            pendingArchiveCleanup.set(cleanup)
            if (closed.get() && pendingArchiveCleanup.compareAndSet(cleanup, null)) {
                runCatching { LocalImports.archives(getApplication()).deleteTemporaryArchive(cleanup.request.artifact) }
            }
        }
        archiveGate.set(!cleaned)
        update { archiveExportCompletionState(it, cleaned, cleanup.message, cleanup.error) }
    }

    fun personalArchiveRestorePickerCancelled() {
        if (closed.get()) return
        state = state.copy(message = "未选择档案包，没有更改现有活动。", error = null)
    }

    fun archiveRestorePickerFailed() {
        if (closed.get()) return
        state = state.copy(message = null, error = "无法打开系统文件选择器，未读取档案包；现有活动没有更改。")
    }

    fun preparePersonalArchiveRestore(uri: Uri) {
        if (closed.get() || state.busy || state.loading || state.archiveRestoreCleanupPending || !archiveRestoreGate.compareAndSet(false, true)) return
        state = state.copy(busy = true, cancellable = false, progress = "正在验证档案包…",
            message = null, error = null, archiveRestorePreview = null)
        executor.execute {
            try {
                val resolver = getApplication<Application>().contentResolver
                val preview = LocalImports.restoreArchives(getApplication()).prepareRestore {
                    try {
                        resolver.openInputStream(uri) ?: throw IOException("ARCHIVE_INPUT_UNAVAILABLE")
                    } catch (failure: SecurityException) {
                        throw PersonalArchiveRestoreException("SOURCE_PERMISSION_DENIED", cause = failure)
                    }
                }
                activeRestorePreview.set(preview)
                if (closed.get()) {
                    activeRestorePreview.compareAndSet(preview, null)
                    runCatching { LocalImports.restoreArchives(getApplication()).cancelRestore(preview) }
                    archiveRestoreGate.set(false)
                    return@execute
                }
                update { it.copy(busy = false, progress = "", archiveRestorePreview = preview) }
            } catch (failure: Exception) {
                archiveRestoreGate.set(false)
                // Diagnostic codes only: never log URI, manifest, paths or exception messages.
                android.util.Log.w("ShanjiArchiveRestore", "preflight_failed:" +
                    ((failure as? PersonalArchiveRestoreException)?.reasonCode ?: "UNKNOWN") +
                    ":" + failure.cause?.javaClass?.simpleName.orEmpty())
                update { it.copy(busy = false, progress = "", archiveRestorePreview = null,
                    error = personalArchiveRestoreErrorMessage(failure)) }
            }
        }
    }

    fun cancelPersonalArchiveRestore() {
        if (closed.get() || state.busy || state.loading) return
        val preview = activeRestorePreview.getAndSet(null) ?: run {
            state = state.copy(archiveRestorePreview = null)
            archiveRestoreGate.set(false)
            return
        }
        val outcome = restoreCleanupOutcome.getAndSet(null)
        state = state.copy(busy = true, progress = "正在清理临时校验文件…", archiveRestorePreview = null,
            message = null, error = null)
        executor.execute {
            val cleaned = runCatching { LocalImports.restoreArchives(getApplication()).cancelRestore(preview) }.getOrDefault(false)
            if (!cleaned) retainRestoreCleanup(preview, outcome)
            archiveRestoreGate.set(!cleaned)
            update { if (outcome == null) restoreCancellationState(it, cleaned)
                else restoreCleanupState(it, cleaned, outcome.message, outcome.error) }
        }
    }

    fun commitPersonalArchiveRestore(preview: PersonalArchiveRestorePreview) {
        if (closed.get() || !canConfirmPersonalArchiveRestore(state, preview) || !activeRestorePreview.compareAndSet(preview, null)) return
        state = state.copy(busy = true, progress = "正在安全写入恢复内容…", archiveRestorePreview = null,
            message = null, error = null)
        executor.execute {
            try {
                val repo = LocalImports.restoreArchives(getApplication())
                val report = repo.commitRestore(preview)
                val refreshed = runCatching { repository.history() }
                val outcome = RestoreCleanupOutcome(personalArchiveRestoreSuccessMessage(report),
                    if (refreshed.isSuccess) null else "恢复已完成，但活动列表未能刷新；请重新检查本地档案。")
                if (!report.temporaryFilesCleaned) retainRestoreCleanup(preview, outcome)
                archiveRestoreGate.set(!report.temporaryFilesCleaned)
                update { current -> restoreCleanupState(current, report.temporaryFilesCleaned, outcome.message, outcome.error)
                    .copy(activities = refreshed.getOrElse { current.activities }, selectedId = null) }
            } catch (failure: Exception) {
                val cleaned = runCatching { LocalImports.restoreArchives(getApplication()).cancelRestore(preview) }.getOrDefault(false)
                if (!cleaned) retainRestoreCleanup(preview, RestoreCleanupOutcome(null, personalArchiveRestoreErrorMessage(failure)))
                archiveRestoreGate.set(!cleaned)
                update { restoreFailureState(it, cleaned, personalArchiveRestoreErrorMessage(failure)) }
            }
        }
    }

    private fun retainRestoreCleanup(preview: PersonalArchiveRestorePreview, outcome: RestoreCleanupOutcome?) {
        restoreCleanupOutcome.set(outcome)
        activeRestorePreview.set(preview)
        if (closed.get() && activeRestorePreview.compareAndSet(preview, null)) {
            restoreCleanupOutcome.set(null)
            runCatching { LocalImports.restoreArchives(getApplication()).cancelRestore(preview) }
        }
    }

    fun saveNotes(activityId: String, revision: Long, notes: String) {
        if (closed.get()) return
        if (state.busy || state.loading) return
        if (notes.length > 2000) {
            state = state.copy(error = "备注最多 2000 字。")
            return
        }
        state = state.copy(busy = true, cancellable = false, progress = "正在保存备注…", error = null, message = null)
        executor.execute {
            try {
                val result = performActivityEdit({ repository.saveNotesWithReceipt(activityId, revision, notes) },
                    { repository.history() })
                update { applyActivityEditResult(it, result, "备注已保存到本机。", "活动已变化，请重新编辑后保存。") }
            } catch (_: Exception) {
                update { it.copy(busy = false, progress = "", error = "备注保存结果无法确认，草稿仍在；请重新检查本地档案。") }
            }
        }
    }

    fun saveTitle(activityId: String, revision: Long, title: String) {
        if (closed.get()) return
        if (state.busy || state.loading) return
        if (title.length > 120) {
            state = state.copy(error = "活动标题最多 120 字。")
            return
        }
        state = state.copy(busy = true, cancellable = false, progress = "正在保存活动标题…", error = null, message = null)
        executor.execute {
            try {
                val result = performActivityEdit({ repository.saveTitleWithReceipt(activityId, revision, title) },
                    { repository.history() })
                update { applyActivityEditResult(it, result, "活动标题已保存到本机。", checkNotNull(titleSaveError(false))) }
            } catch (_: Exception) {
                update { it.copy(busy = false, progress = "", error = "活动标题保存结果无法确认，草稿仍在；请重新检查本地档案。") }
            }
        }
    }

    fun attachPhoto(activityId: String, uri: Uri) {
        saveActivityPhoto(activityId, uri, asCover = false)
    }

    internal fun saveActivityCover(activityId: String, uri: Uri): Boolean =
        saveActivityPhoto(activityId, uri, asCover = true)

    private fun saveActivityPhoto(activityId: String, uri: Uri, asCover: Boolean): Boolean {
        if (closed.get() || state.busy || state.loading || state.activities.none { it.activity.id == activityId }) return false
        val fallbackActivities = state.activities
        state = state.copy(busy = true, cancellable = false,
            progress = if (asCover) "正在保存封面…" else "正在保存照片到本机…", error = null, message = null)
        executor.execute {
            try {
                val resolver = getApplication<Application>().contentResolver
                val mimeType = resolver.getType(uri) ?: throw PhotoAttachmentException("UNSUPPORTED_MIME_TYPE")
                val openPhoto = {
                    resolver.openInputStream(uri) ?: throw java.io.IOException("PHOTO_INPUT_UNAVAILABLE")
                }
                if (asCover) photoRepository.attachCoverPhoto(activityId, mimeType, openPhoto)
                else photoRepository.attachPhoto(activityId, mimeType, openPhoto)
                val history = runCatching { repository.history() }.getOrDefault(fallbackActivities)
                val previews = if (asCover) null else runCatching { loadPhotoPreviews(activityId) }
                update { current ->
                    val detailOwnsPreviews = previews != null && current.selectedId == activityId
                    current.copy(busy = false, progress = "", activities = history,
                        coverRevisions = current.coverRevisions +
                            (activityId to (current.coverRevisions.getOrDefault(activityId, 0L) + 1)),
                        photoPreviews = if (detailOwnsPreviews) previews?.getOrDefault(emptyList()).orEmpty() else current.photoPreviews,
                        loadingPhotos = if (detailOwnsPreviews) false else current.loadingPhotos,
                        photoLoadFailed = if (detailOwnsPreviews) previews?.isFailure == true else current.photoLoadFailed,
                        message = if (asCover) "活动封面已保存到本机。" else "照片已关联到这项活动，并保存在本机。",
                        error = null)
                }
            } catch (failure: Exception) {
                update { it.copy(busy = false, progress = "", error = photoAttachmentErrorMessage(failure)) }
            }
        }
        return true
    }

    internal suspend fun recentActivityThumbnail(activityId: String): ImageBitmap? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                photoRepository.photosForActivity(activityId).firstOrNull()?.let { photo ->
                    photoRepository.verifiedPhotoFile(photo.id)?.let(::decodePhotoThumbnail)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }

    private fun loadPhotoPreviews(activityId: String): List<ActivityPhotoPreview> =
        photoRepository.photosForActivity(activityId).map { row ->
            val thumbnail = photoRepository.verifiedPhotoFile(row.id)?.let(::decodePhotoThumbnail)
            ActivityPhotoPreview(row.id, thumbnail, row.caption, row)
        }

    internal fun deletePhoto(target: PhotoDeletionTarget) {
        if (closed.get() || !photoMetadataEditAllowed(state, target.activityId)) return
        if (!photoDeletionTargetMatches(target, state.selectedId, state.photoPreviews)) {
            state = state.copy(error = "照片已变化，未删除；请重新检查后确认。", message = null)
            return
        }
        // Invalidate older detail/photo callbacks; do not reload the activity or its title/notes draft.
        val detailGeneration = ++detailSelectionGeneration
        state = state.copy(busy = true, cancellable = false, progress = "正在删除照片…", error = null, message = null)
        executor.execute {
            try {
                when (val result = photoRepository.deletePhoto(target.activityId, target.expected)) {
                    is PhotoDeletionResult.Deleted, PhotoDeletionResult.PhotoNotFound -> {
                        val absent = result == PhotoDeletionResult.PhotoNotFound
                        val pending = (result as? PhotoDeletionResult.Deleted)?.cleanupPending == true
                        update { photoRemovedState(it, target, null, pending, absent, refreshFailed = false,
                            detailCurrent = detailSelectionGeneration == detailGeneration)
                            .copy(busy = true, progress = "正在刷新照片…") }
                        val previews = runCatching { loadPhotoPreviews(target.activityId) }
                        update { current -> photoRemovedState(current, target,
                            previews.getOrNull()?.takeIf { detailSelectionGeneration == detailGeneration },
                            pending, absent, refreshFailed = previews.isFailure,
                            detailCurrent = detailSelectionGeneration == detailGeneration) }
                    }
                    PhotoDeletionResult.PhotoChanged -> update { it.copy(busy = false, progress = "",
                        error = "照片说明或排序已变化，未删除；请重新检查照片后再次确认。") }
                    PhotoDeletionResult.ActivityNotFound -> update { current ->
                        if (current.selectedId == target.activityId) ++detailSelectionGeneration
                        activityAbsentState(current, target.activityId, current.activities)
                    }
                }
            } catch (_: Exception) {
                update { it.copy(busy = false, progress = "", error = "照片删除结果无法确认，请重新检查照片；不要重复确认。") }
            }
        }
    }

    fun savePhotoCaption(activityId: String, photoId: String, expectedCaption: String?, caption: String) {
        if (closed.get()) return
        if (!photoMetadataEditAllowed(state, activityId) || caption.length > PHOTO_CAPTION_LIMIT) return
        state = state.copy(busy = true, cancellable = false, progress = "正在保存照片说明…",
            error = null, message = null, photoCaptionSavedId = null)
        executor.execute {
            try {
                val saved = photoRepository.savePhotoCaption(activityId, photoId, expectedCaption, normalizedPhotoCaption(caption))
                val previews = runCatching { loadPhotoPreviews(activityId) }
                update { current -> if (current.selectedId != activityId) current.copy(busy = false) else current.copy(busy = false,
                    photoPreviews = if (current.selectedId != activityId) current.photoPreviews else
                        previews.getOrElse { current.photoPreviews.map { photo ->
                            if (saved && photo.photoId == photoId) photo.copy(caption = normalizedPhotoCaption(caption), deletionIdentity = null) else photo
                        } },
                    photoLoadFailed = if (current.selectedId == activityId) previews.isFailure else current.photoLoadFailed,
                    photoCaptionSavedId = if (saved && current.selectedId == activityId) photoId else null,
                    message = if (saved) "照片说明已保存到本机。" + if (previews.isFailure) "照片列表需重新检查。" else "" else null,
                    error = if (saved) null else "照片说明已变化或照片不再属于此活动，未覆盖现有内容。草稿仍在；取消后重新检查照片，再编辑。") }
            } catch (_: Exception) {
                update { if (it.selectedId != activityId) it.copy(busy = false) else it.copy(busy = false, error = "照片说明保存结果无法确认，草稿仍在。请取消后重新检查照片，再编辑。") }
            }
        }
    }

    fun beginPhotoCaptionEdit() {
        if (closed.get()) return
        if (!state.busy) state = state.copy(error = null, message = null, photoCaptionSavedId = null)
    }

    fun movePhoto(activityId: String, photoId: String, direction: Int) {
        if (closed.get()) return
        if (!photoMetadataEditAllowed(state, activityId)) return
        val expectedOrder = state.photoPreviews.map { it.photoId }
        val newOrder = movedPhotoOrder(expectedOrder, photoId, direction) ?: return
        state = state.copy(busy = true, cancellable = false, progress = "正在保存照片顺序…", error = null, message = null)
        executor.execute {
            try {
                val saved = photoRepository.reorderPhotos(activityId, expectedOrder, newOrder)
                val previews = runCatching { loadPhotoPreviews(activityId) }
                update { current -> if (current.selectedId != activityId) current.copy(busy = false) else current.copy(busy = false,
                    photoPreviews = if (current.selectedId != activityId) current.photoPreviews else previews.getOrElse {
                        if (saved) newOrder.mapNotNull { id -> current.photoPreviews.firstOrNull { it.photoId == id }?.copy(deletionIdentity = null) } else current.photoPreviews
                    },
                    photoLoadFailed = if (current.selectedId == activityId) previews.isFailure else current.photoLoadFailed,
                    message = if (saved) "照片顺序已保存到本机。" + if (previews.isFailure) "照片列表需重新检查。" else "" else null,
                    error = if (saved) null else "照片列表已变化，未覆盖现有顺序；请重新检查照片后再排序。") }
            } catch (_: Exception) {
                update { if (it.selectedId != activityId) it.copy(busy = false) else it.copy(busy = false, error = "照片顺序保存结果无法确认，请重新检查照片。") }
            }
        }
    }

    private fun loadTrackPreview(activity: SavedActivity): TrackPreviewLoad = when (val result = repository.loadTrack(activity)) {
        is SavedTrackLoadResult.Loaded -> {
            val outline = result.recordedProjection?.outline?.copy(elevationProfile = ElevationProfileBuilder.build(result.track))
                ?: TrackOutlineBuilder.build(result.track, includeElevation = true)
                    .copy(recoveryDisplayUnavailable = result.recoveryDisplayUnavailable)
            // Reuse verified full reference points, not sampled outline points or unconfirmed recordings.
            val reference = savedRouteReference(activity, result)
            val analysis = reference?.let { runCatching { RouteElevationAnalysis.build(it) } }
            TrackPreviewLoad(outline, true, null, analysis?.getOrNull(), when {
                reference == null -> "线路确认数据不足，交互海拔分析暂不可用；原始预览与活动统计仍保留。"
                analysis?.isFailure == true -> "交互海拔分析暂时无法计算；原 GPX 与活动统计未被改写。"
                else -> null
            })
        }
        else -> TrackPreviewLoad(null, false, savedTrackLoadMessage(result))
    }

    private fun decodePhotoThumbnail(file: java.io.File): ImageBitmap? = decodePhotoForViewing(file, maxDimension = 512)

    fun refresh() {
        if (closed.get()) return
        if (!refreshGate.begin(state.busy)) return
        val detailGeneration = ++detailSelectionGeneration
        val selectedId = state.selectedId
        val selectedBeforeRefresh = selectedId?.let { id -> state.activities.firstOrNull { it.activity.id == id } }
        state = state.copy(
            loading = true,
            progress = "正在检查本地档案…",
            error = null,
            photoPreviews = if (selectedId == null) state.photoPreviews else emptyList(),
            loadingPhotos = selectedId != null,
            photoLoadFailed = false,
            checkingGpxShare = selectedBeforeRefresh?.asset?.state == "ready",
            gpxShareIntent = null,
            trackPreviewLoading = selectedId != null,
            trackPreviewLoaded = false,
            trackOutline = null,
            routeElevationAnalysis = null,
            elevationAnalysisMessage = null,
            trackPreviewMessage = null,
        )
        executor.execute {
            try {
                val recovery = repository.recover()
                val history = repository.history()
                val selected = selectedId?.let { id -> history.firstOrNull { it.activity.id == id } }
                val photos = selected?.let { runCatching { loadPhotoPreviews(it.activity.id) } }
                val trackPreview = selected?.let { runCatching { loadTrackPreview(it) }.getOrElse { failure ->
                    TrackPreviewLoad(null, false, savedTrackReadFailureMessage(failure))
                } }
                val shareIntent = selected?.takeIf { it.asset.state == "ready" }?.let { activity ->
                    runCatching { GpxExportShare.createShareIntent(getApplication(), activity) }.getOrNull()
                }
                update { current ->
                    val detailIsCurrent = detailSelectionGeneration == detailGeneration && current.selectedId == selectedId
                    current.copy(
                        loading = false,
                        progress = "",
                        activities = history,
                        recoveryWarning = recoveryNotice(recovery),
                        photoPreviews = if (detailIsCurrent) photos?.getOrDefault(emptyList()).orEmpty() else current.photoPreviews,
                        loadingPhotos = if (detailIsCurrent) false else current.loadingPhotos,
                        photoLoadFailed = if (detailIsCurrent) photos?.isFailure == true else current.photoLoadFailed,
                        checkingGpxShare = if (detailIsCurrent) false else current.checkingGpxShare,
                        gpxShareIntent = if (detailIsCurrent) shareIntent else current.gpxShareIntent,
                        trackPreviewLoading = if (detailIsCurrent) false else current.trackPreviewLoading,
                        trackPreviewLoaded = if (detailIsCurrent) trackPreview?.loaded == true else current.trackPreviewLoaded,
                        trackOutline = if (detailIsCurrent) trackPreview?.outline else current.trackOutline,
                        routeElevationAnalysis = if (detailIsCurrent) trackPreview?.elevationAnalysis else current.routeElevationAnalysis,
                        elevationAnalysisMessage = if (detailIsCurrent) trackPreview?.elevationMessage else current.elevationAnalysisMessage,
                        trackPreviewMessage = if (detailIsCurrent) trackPreview?.message else current.trackPreviewMessage,
                ) }
            } catch (_: Exception) {
                update { current ->
                    val detailIsCurrent = detailSelectionGeneration == detailGeneration && current.selectedId == selectedId
                    current.copy(
                        loading = false,
                        progress = "",
                        loadingPhotos = if (detailIsCurrent) false else current.loadingPhotos,
                        photoLoadFailed = if (detailIsCurrent) selectedId != null else current.photoLoadFailed,
                        trackPreviewLoading = if (detailIsCurrent) false else current.trackPreviewLoading,
                        checkingGpxShare = if (detailIsCurrent) false else current.checkingGpxShare,
                        error = "本地档案暂时无法读取。原数据未被清除，请重试。") }
            } finally {
                main.post { refreshGate.finish() }
            }
        }
    }

    fun import(uri: Uri, wgs84Confirmed: Boolean) {
        if (closed.get()) return
        if (state.busy || state.loading || state.duplicateCandidate != null) return
        if (!wgs84Confirmed) { state = state.copy(error = "请先确认文件使用 WGS84 坐标，来源不明时不要导入。"); return }
        gate.begin()
        state = state.copy(busy = true, cancellable = true, progress = "正在复制 GPX…", error = null, message = null)
        executor.execute {
            var commitStarted = false
            try {
                val resolver = getApplication<Application>().contentResolver
                val name = try {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                } catch (_: Exception) { null }
                var lastUpdate = 0L
                val control = WorkControl(checkCancelled = {
                    gate.checkCancelled()
                    if (closed.get()) throw CancellationException()
                }, onProgress = { phase, count ->
                    val now = System.nanoTime()
                    if (now - lastUpdate > 150_000_000) {
                        lastUpdate = now
                        val label = when (phase) {
                            WorkPhase.READ -> "正在读取 GPX（${count / 1024} KB）…"
                            WorkPhase.PARSE -> "正在解析轨迹（$count 点）…"
                            WorkPhase.ANALYZE -> "正在分析轨迹（$count 点）…"
                        }
                        update { it.copy(progress = label) }
                    }
                })
                val result = repository.importGpx(UUID.randomUUID().toString(),
                    { resolver.openInputStream(uri) ?: throw java.io.IOException("INPUT_UNAVAILABLE") }, name,
                    CoordinateSystem.WGS84, control, committing = {
                        gate.beginCommit()
                        commitStarted = true
                        update { it.copy(cancellable = false, progress = "正在安全保存，请稍候…") }
                    }, detectDuplicateOnly = true)
                val history = repository.history()
                if (result.duplicate) {
                    // Resolve the cancel/detection race without creating any durable record.
                    if (!commitStarted) gate.beginCommit()
                    val candidate = history.firstOrNull { it.activity.id == result.activityId }
                        ?: throw OperationConflictException()
                    update {
                        duplicateSaveOperationId = null
                        it.copy(busy = false, cancellable = false, progress = "", activities = history,
                        duplicateCandidate = candidate, duplicateSaveConfirmed = false,
                        message = "发现相同 GPX，请选择如何处理；目前没有新增活动。") }
                } else openImportedActivity(history, result.activityId, "已保存到本机。")
            } catch (_: CancellationException) {
                update { it.copy(busy = false, cancellable = false, progress = "",
                    message = if (commitStarted) null else "已取消，没有新增活动。",
                    error = if (commitStarted) "保存结果尚未确认，请重新检查本地档案；已开始的保存会尝试恢复。" else null) }
            } catch (failure: Exception) {
                update { it.copy(busy = false, cancellable = false, progress = "", error = importErrorMessage(failure)) }
            } finally {
                gate.finish()
            }
        }
    }

    private fun update(change: (ImportScreenState) -> ImportScreenState) {
        main.post { if (!closed.get()) state = change(state) }
    }

    override fun onCleared() {
        closed.set(true)
        referenceExporter.close()
        gate.cancel()
        pendingArchive.getAndSet(null)?.let { pending ->
            runCatching {
                executor.execute {
                    runCatching { LocalImports.archives(getApplication()).deleteTemporaryArchive(pending.artifact) }
                }
            }
        }
        pendingArchiveCleanup.getAndSet(null)?.let { cleanup ->
            runCatching {
                executor.execute {
                    runCatching { LocalImports.archives(getApplication()).deleteTemporaryArchive(cleanup.request.artifact) }
                }
            }
        }
        activeRestorePreview.getAndSet(null)?.let { preview ->
            runCatching {
                executor.execute { runCatching { LocalImports.restoreArchives(getApplication()).cancelRestore(preview) } }
            }
        }
        restoreCleanupOutcome.set(null)
        executor.shutdown() // An in-flight durable commit is allowed to finish.
    }
}

internal fun recoveryNotice(report: RecoveryReport): String? = when {
    report.pending > 0 || report.unindexedFiles > 0 -> "有 ${report.pending} 项导入待恢复、${report.unindexedFiles} 个未关联文件。原件已保留；可点击重新检查。"
    report.recovered > 0 -> "已恢复 ${report.recovered} 项中断的导入。"
    else -> null
}

internal fun importErrorMessage(error: Exception): String = when (error) {
    is GpxException -> when (error.code) {
        GpxErrorCode.FILE_TOO_LARGE -> "文件超过 20 MiB，未导入。"
        GpxErrorCode.COORDINATE_UNRESOLVED -> "坐标来源未确认，未导入。"
        GpxErrorCode.NO_TRACK_POINTS, GpxErrorCode.EMPTY_FILE -> "文件中没有可导入的轨迹点。"
        GpxErrorCode.UNSUPPORTED_GPX_VERSION -> "目前仅支持 GPX 1.1 轨迹文件。"
        GpxErrorCode.UNSUPPORTED_ENCODING -> "文件不是受支持的 UTF-8 编码。"
        GpxErrorCode.INVALID_COORDINATE -> "轨迹包含无效坐标，未导入。"
        GpxErrorCode.UNSAFE_XML -> "文件包含不允许的 XML 声明，未导入。"
        GpxErrorCode.MALFORMED_XML -> "GPX 文件结构损坏，未导入。"
        else -> "文件超过轨迹解析安全限制，未导入（${error.code.name}）。"
    }
    is SecurityException -> "无法读取所选文件，请重新选择并授予读取权限。"
    is IntegrityException -> "原件完整性校验失败。已有文件与档案未被覆盖，请重新检查。"
    is OperationConflictException -> "导入请求发生冲突，已有档案未被覆盖。"
    else -> "读取或保存失败，请检查可用空间后重新检查。若保存已开始，重试会恢复，不会重复新增。"
}

internal fun photoAttachmentErrorMessage(error: Exception): String = when (error) {
    is PhotoAttachmentException -> when (error.reasonCode) {
        "UNSUPPORTED_MIME_TYPE" -> "照片格式暂不支持，请选择 JPEG、PNG 或 WebP 图片。"
        "PHOTO_TOO_LARGE" -> "照片超过 20 MiB，未添加；请选择较小的图片。"
        "PHOTO_CONTENT_MIME_MISMATCH" -> "照片内容与文件类型不一致，未添加；请换一张图片重试。"
        "ACTIVITY_NOT_FOUND" -> "活动已变化，请返回列表并重新打开后添加照片。"
        else -> "照片保存失败，原有活动和照片未被更改，请重试。"
    }
    is SecurityException -> "无法读取所选照片，请重新选择后重试。"
    else -> "照片保存失败，原有活动和照片未被更改，请重试。"
}

private data class TrackPreviewLoad(val outline: TrackOutline?, val loaded: Boolean, val message: String?,
    val elevationAnalysis: RouteElevationAnalysis? = null, val elevationMessage: String? = null)
private data class PendingPersonalArchive(val requestId: String, val artifact: PersonalArchiveArtifact, val routesOnly: Boolean, val selectedRouteCount: Int?)
private data class PendingArchiveCleanup(val request: PendingPersonalArchive, val message: String?, val error: String?)
private data class RestoreCleanupOutcome(val message: String?, val error: String?)

internal fun copyVerifiedArchive(
    input: InputStream,
    output: OutputStream,
    expectedSize: Long,
    expectedSha256: String,
): Long {
    require(expectedSize >= 0L)
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(16 * 1024)
    var copied = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (count == 0) continue
        copied += count
        if (copied > expectedSize) throw IOException("ARCHIVE_SIZE_MISMATCH")
        digest.update(buffer, 0, count)
        output.write(buffer, 0, count)
    }
    output.flush()
    val actualSha256 = digest.digest().joinToString("") { byte ->
        val value = byte.toInt() and 0xff
        "0123456789abcdef"[value ushr 4].toString() + "0123456789abcdef"[value and 0x0f]
    }
    if (copied != expectedSize || actualSha256 != expectedSha256) throw IOException("ARCHIVE_COPY_VERIFY_FAILED")
    return copied
}

internal fun personalArchivePreparationErrorMessage(failure: Exception): String {
    val reason = (failure as? PersonalArchiveExportException)?.reasonCode.orEmpty()
    return when {
        reason.startsWith("ARCHIVE_WRITER_") && reason.endsWith("_LIMIT") ->
            "档案内容超过当前恢复容量，未生成可用档案包。可改用单条 GPX 导出保留所需轨迹；现有资料未更改。"
        reason == "INVALID_ROUTE_SELECTION" -> "未生成路线档案包，请重新选择至少一条不同的路线。"
        reason == "ROUTE_SELECTION_CHANGED" -> "所选路线已变化或已删除，未生成档案包。请返回路线库刷新并重新确认。"
        reason == "NO_PERSONAL_ROUTES" -> "个人路线库为空，未生成路线档案包。请先导入或另存路线。"
        reason == "DATA_CHANGED" -> "导出期间档案内容发生变化，未生成档案包。请重新检查后再试。"
        reason == "TEMP_STORAGE_UNAVAILABLE" || reason == "ARCHIVE_EMPTY" || reason == "ARCHIVE_WRITE_FAILED" ||
            reason.startsWith("ARCHIVE_WRITER_") -> "暂时无法在本机生成档案包。原有活动与照片未被修改，请稍后重试。"
        reason.endsWith("_MISSING") || reason.endsWith("_CORRUPT") || reason.endsWith("_READ_FAILED") ||
            reason.contains("UNSUPPORTED") -> "部分个人轨迹或照片暂时无法校验，未生成档案包。原有活动与照片未被修改。"
        else -> "本机档案暂时无法导出。原有活动与照片未被修改，请重新检查后重试。"
    }
}

internal fun personalArchiveCopyFailureMessage(temporaryFileCleaned: Boolean): String = buildString {
    append("导出复制失败。目标文件可能不完整，请不要将其作为备份使用；可重新导出到新文件。")
    if (!temporaryFileCleaned) append("本机临时档案文件也未能清理，请检查可用存储。")
}

internal fun personalArchiveSuccessMessage(temporaryFileCleaned: Boolean, routesOnly: Boolean = false,
    selectedRouteCount: Int? = null): String = buildString {
    if (routesOnly) {
        append(if (selectedRouteCount != null) "所选 $selectedRouteCount 条路线档案包已保存，" else "路线库档案包已保存，")
        append("仅包含个人路线及其来源和保存信息，不含活动、活动参考快照、照片或备注。可使用“从档案包恢复”追加恢复路线；不是完整个人档案备份。原始GPX可能含时间、位置及其他信息，请妥善保管。")
    } else append("个人档案包已保存，包含个人徒步轨迹与照片、个人路线及已完成活动的参考快照；可在本机活动档案中选择此文件追加恢复。未完成记录不在包内，请妥善保管。")
    if (!temporaryFileCleaned) append("本机临时文件未能清理，请检查可用存储。")
}

internal fun personalArchiveRestoreErrorMessage(failure: Exception): String {
    if (failure is SecurityException) return "无法读取所选档案包，请重新选择并允许读取。现有活动没有更改。"
    val reason = (failure as? PersonalArchiveRestoreException)?.reasonCode.orEmpty()
    return when {
        reason == "SOURCE_PERMISSION_DENIED" -> "无法读取所选档案包，请重新选择并允许读取。现有活动没有更改。"
        reason == "PREVIEW_STALE" || reason == "DATABASE_RECHECK_FAILED" ->
            "确认期间本机档案发生变化，未执行恢复。请重新选择档案包并检查预览。"
        reason == "STAGING_UNAVAILABLE" || reason.contains("STORAGE") || reason.contains("DISK") ->
            "本机可用空间或文件权限不足，未完成恢复；现有活动没有被覆盖。请检查存储后重试。"
        reason == "ARCHIVE_READ_FAILED" || reason == "INVALID_OR_UNREADABLE_ARCHIVE" ||
            reason.startsWith("INVALID_") || reason.startsWith("MANIFEST_") || reason.startsWith("ENTRY_") ||
            reason.startsWith("NON_CANONICAL_") || reason.startsWith("SCHEMA_") || reason.startsWith("VERSION_") ||
            reason.startsWith("STAGING_SIZE_") || reason.startsWith("STAGING_SHA256_") ||
            reason in setOf("ARCHIVE_SIZE_LIMIT", "ACTIVITY_COUNT_LIMIT", "TOTAL_UNCOMPRESSED_SIZE_LIMIT",
                "UNLISTED_ENTRY", "UNKNOWN_ACTIVITY", "UNKNOWN_FILE_KIND", "FILE_ACTIVITY_MISMATCH",
                "PHOTO_ID_MISMATCH", "TRACK_ASSET_ID_MISMATCH", "INVALID_ENTRY_PATH") ->
            "档案包无法通过完整性验证，没有写入活动。请确认文件完整后重试。"
        else -> "恢复未完成；已有活动不会被覆盖。请重新检查档案包与可用空间后重试。"
    }
}

internal fun personalArchiveRestoreSuccessMessage(report: PersonalArchiveRestoreReport): String =
    "恢复完成：新增 ${report.activitiesAdded} 项活动和 ${report.photosAdded} 张照片；跳过已存在 ${report.existingActivitiesSkipped} 项、冲突 ${report.conflictingActivitiesSkipped} 项；复用 ${report.tracksReused} 条轨迹。" +
        if (report.routesAdded + report.existingRoutesSkipped + report.conflictingRoutesSkipped + report.referenceSnapshotsAdded > 0)
            " 路线新增 ${report.routesAdded} 条、已存在跳过 ${report.existingRoutesSkipped} 条、冲突跳过 ${report.conflictingRoutesSkipped} 条；参考快照新增 ${report.referenceSnapshotsAdded} 份。" else ""

internal fun savedTrackLoadMessage(result: SavedTrackLoadResult): String? = when (result) {
    is SavedTrackLoadResult.Loaded -> null
    SavedTrackLoadResult.ActivityNotFound, SavedTrackLoadResult.AssetNotFound -> "这项活动的轨迹档案已不存在；已保存的活动摘要仍保留。请返回列表刷新。"
    SavedTrackLoadResult.ActivityChanged -> "活动或原件刚刚发生变化。为避免显示过期路线，请重新检查活动。"
    SavedTrackLoadResult.AssetNotReady -> "原 GPX 当前不可用；已保存的活动摘要仍保留。请刷新后重试。"
    SavedTrackLoadResult.TrackFileMissing -> "原 GPX 文件缺失；活动与统计摘要仍保留。"
    SavedTrackLoadResult.TrackFileCorrupt -> "原 GPX 完整性校验未通过；活动与统计摘要仍保留。"
    SavedTrackLoadResult.UnsupportedAsset -> "这份文件暂不支持轨迹预览；已保存的活动摘要仍保留。"
    SavedTrackLoadResult.InvalidGpx -> "原 GPX 无法解析；活动与统计摘要仍保留。"
    SavedTrackLoadResult.ReadFailed -> "原 GPX 暂时无法读取；活动与统计摘要仍保留，请重试。"
}

internal fun titleSaveError(saved: Boolean): String? = if (saved) null else "活动已变化，请重新打开后编辑标题。"

internal fun savedTrackReadFailureMessage(failure: Throwable): String = when (failure) {
    is SecurityException -> "当前无法读取原 GPX；活动与统计摘要仍保留，请稍后重试。"
    else -> "轨迹暂时无法读取；活动与统计摘要仍保留，请重试。"
}
