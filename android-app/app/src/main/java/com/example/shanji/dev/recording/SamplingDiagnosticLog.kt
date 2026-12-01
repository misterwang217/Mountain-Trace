package com.example.shanji.dev.recording

import java.io.File
import java.security.MessageDigest
import java.util.UUID

internal enum class SamplingDiagnosticEvent {
    SERVICE_CREATED, SERVICE_DESTROYED, LISTENER_REQUESTED, LISTENER_REGISTERED, LISTENER_REQUEST_FAILED,
    LISTENER_REMOVED, LISTENER_REMOVAL_FAILED, PROVIDER_DISABLED, CALLBACK_RECEIVED, CALLBACK_IGNORED,
    CALLBACK_REJECTED, CHECKPOINT_ACCEPTED, ACCESS_REVOKED, RECORDING_FAILED,
}

/** Best-effort debug evidence, separate from the durable journal. Use the shared diagnostic writer.
 * No coordinates, raw session identities, wall-clock times or arbitrary error strings are persisted.
 * Random instance tokens and domain-separated session digests allow debug evidence correlation.
 * Relative times restart at SERVICE_CREATED. Rotation bounds storage; this is not a complete audit.
 */
internal class SamplingDiagnosticLog(
    private val file: File,
    private val originElapsedNanos: Long,
    private val maxFileBytes: Int = 64 * 1024,
) {
    internal val instanceToken = UUID.randomUUID().toString().replace("-", "")
    init { require(maxFileBytes >= 512) }

    fun append(
        event: SamplingDiagnosticEvent,
        elapsedNanos: Long,
        registration: Long,
        durablePoints: Long,
        reason: String? = null,
        writerDelayMs: Long? = null,
        sessionId: String? = null,
    ): Boolean = runCatching {
        val relativeMs = if (elapsedNanos >= originElapsedNanos && originElapsedNanos >= 0L) {
            (elapsedNanos - originElapsedNanos) / 1_000_000L
        } else 0L
        // Whitelisting is intentional: unknown reasons cannot carry exception text or identities.
        val safeReason = when (reason) {
            null -> "none"
            "inactive_registration", "stale_registration", "other_session", "active_session_exists",
            "access_revoked", "mock_location", "location_observation_time",
            "invalid_sample", "session_mismatch", "sequence_or_segment_order", "elapsed_realtime_order",
            "horizontal_accuracy", "horizontal_accuracy_missing", "sampling_interval", "speed_jump", "startup_stabilizing" -> reason
            else -> "other"
        }
        val delay = writerDelayMs?.let { ",\"writerDelayMs\":${it.coerceAtLeast(0)}" } ?: ""
        val sessionToken = sessionId?.takeIf {
            it.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
        }?.let {
            MessageDigest.getInstance("SHA-256").digest(
                ("shanji-diagnostic-session/v2:" + it).toByteArray(Charsets.UTF_8),
            ).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
        }
        val encodedSessionToken = sessionToken?.let { "\"$it\"" } ?: "null"
        val line = "{\"version\":2,\"instanceToken\":\"$instanceToken\",\"sessionToken\":$encodedSessionToken," +
            "\"event\":\"${event.name}\",\"relativeMs\":$relativeMs," +
            "\"registration\":${registration.coerceAtLeast(0)},\"durablePoints\":${durablePoints.coerceAtLeast(0)}," +
            "\"reason\":\"$safeReason\"$delay}\n"
        val bytes = line.toByteArray(Charsets.UTF_8)
        check(bytes.size <= maxFileBytes)
        val parent = checkNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        // An oversized pre-existing file cannot be retained as an oversized rotated file.
        if (file.length() > maxFileBytes) check(file.delete())
        val previous = File(parent, "${file.name}.previous")
        if (previous.length() > maxFileBytes) check(previous.delete())
        if (file.length() > maxFileBytes - bytes.size) {
            check(!previous.exists() || previous.delete())
            check(file.renameTo(previous))
        }
        file.appendBytes(bytes)
        true
    }.getOrDefault(false)
}
