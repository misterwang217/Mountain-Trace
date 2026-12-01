package com.example.shanji.dev.recording.startup

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

internal enum class StartupCodecFailure {
    BUDGET_EXCEEDED, BAD_HEADER, UNSUPPORTED_VERSION, WRONG_TYPE, TRUNCATED,
    INVALID_UTF8, INVALID_VALUE, UNKNOWN_ENUM, TRAILING_BYTES
}

internal class StartupObservationCodecException(val reason: StartupCodecFailure) :
    IllegalArgumentException("STARTUP_CODEC_${reason.name}")

/** Bounded payload codec only: file version, framing, checksum and durability belong to the store. */
internal object StartupObservationCodec {
    const val MAX_PAYLOAD_BYTES = 16 * 1024
    const val MAX_STRING_BYTES = 4096
    private const val MAGIC = 0x53544F42 // STOB
    private const val VERSION = 1
    private const val WINDOW = 1
    private const val OBSERVATION = 2

    fun encodeWindow(token: StartupWindowToken): ByteArray = encode(WINDOW) {
        string(token.sessionId)
        writeLong(token.registrationEpoch)
        writeInt(token.segmentIndex)
        writeLong(token.buttonElapsedNanos)
        writeLong(token.serviceElapsedNanos)
        writeLong(token.registeredElapsedNanos)
        writeLong(token.deadlineElapsedNanos)
    }

    fun decodeWindow(bytes: ByteArray): StartupWindowToken = decode(bytes, WINDOW) {
        StartupWindowToken(requiredString(), long, int, long, long, long, long)
    }

    fun encodeObservation(envelope: StartupObservation): ByteArray = encode(OBSERVATION) {
        string(envelope.identity.sessionId)
        writeLong(envelope.identity.registrationEpoch)
        writeLong(envelope.identity.ordinal)
        writeInt(envelope.segmentIndex)
        nullableLong(envelope.observedElapsedNanos)
        writeLong(envelope.receivedElapsedNanos)
        nullableDouble(envelope.latitudeDeg)
        nullableDouble(envelope.longitudeDeg)
        string(envelope.provider)
        nullableDouble(envelope.reportedAccuracyMeters)
        writeByte(if (envelope.isMock) 1 else 0)
        writeByte(when (envelope.disposition) {
            StartupInputDisposition.OBSERVED -> 0
            StartupInputDisposition.REJECTED -> 1
            StartupInputDisposition.INVALID -> 2
        })
        string(envelope.sourceReason)
        nullableLong(envelope.observedAtUtcMillis)
        nullableLong(envelope.receivedAtUtcMillis)
    }

    fun decodeObservation(bytes: ByteArray): StartupObservation = decode(bytes, OBSERVATION) {
        val identity = StartupObservationIdentity(requiredString(), long, long)
        val segment = int
        val observedElapsed = nullableLong()
        val receivedElapsed = long
        val latitude = nullableDouble()
        val longitude = nullableDouble()
        val provider = string()
        val accuracy = nullableDouble()
        val mock = flag()
        val disposition = when (get().toInt() and 255) {
            0 -> StartupInputDisposition.OBSERVED
            1 -> StartupInputDisposition.REJECTED
            2 -> StartupInputDisposition.INVALID
            else -> fail(StartupCodecFailure.UNKNOWN_ENUM)
        }
        val reason = string()
        val observedUtc = nullableLong()
        val receivedUtc = nullableLong()
        StartupObservation(identity, segment, observedElapsed, receivedElapsed, latitude, longitude,
            provider, accuracy, mock, disposition, reason, observedUtc, receivedUtc)
    }

    private fun encode(type: Int, body: DataOutputStream.() -> Unit): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use {
            it.writeInt(MAGIC)
            it.writeByte(VERSION)
            it.writeByte(type)
            it.body()
        }
        if (output.size() > MAX_PAYLOAD_BYTES) fail(StartupCodecFailure.BUDGET_EXCEEDED)
        return output.toByteArray()
    }

    private fun <T> decode(bytes: ByteArray, type: Int, body: ByteBuffer.() -> T): T {
        if (bytes.size > MAX_PAYLOAD_BYTES) fail(StartupCodecFailure.BUDGET_EXCEEDED)
        val input = ByteBuffer.wrap(bytes)
        try {
            if (input.int != MAGIC) fail(StartupCodecFailure.BAD_HEADER)
            if ((input.get().toInt() and 255) != VERSION) fail(StartupCodecFailure.UNSUPPORTED_VERSION)
            if ((input.get().toInt() and 255) != type) fail(StartupCodecFailure.WRONG_TYPE)
            val result = input.body()
            if (input.hasRemaining()) fail(StartupCodecFailure.TRAILING_BYTES)
            return result
        } catch (failure: StartupObservationCodecException) {
            throw failure
        } catch (_: BufferUnderflowException) {
            fail(StartupCodecFailure.TRUNCATED)
        } catch (_: IllegalArgumentException) {
            fail(StartupCodecFailure.INVALID_VALUE)
        }
    }

    private fun DataOutputStream.string(value: String?) {
        if (value == null) { writeInt(-1); return }
        // UTF-8 cannot use fewer bytes than UTF-16 code units for a well-formed input.
        if (value.length > MAX_STRING_BYTES) fail(StartupCodecFailure.BUDGET_EXCEEDED)
        val encoded = try {
            Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        } catch (_: CharacterCodingException) { fail(StartupCodecFailure.INVALID_UTF8) }
        if (encoded.remaining() > MAX_STRING_BYTES) fail(StartupCodecFailure.BUDGET_EXCEEDED)
        writeInt(encoded.remaining())
        while (encoded.hasRemaining()) writeByte(encoded.get().toInt())
    }

    private fun ByteBuffer.string(): String? {
        val length = int
        if (length == -1) return null
        if (length < 0) fail(StartupCodecFailure.INVALID_VALUE)
        if (length > MAX_STRING_BYTES) fail(StartupCodecFailure.BUDGET_EXCEEDED)
        if (length > remaining()) fail(StartupCodecFailure.TRUNCATED)
        // Decode a bounded view; never allocate according to an unchecked length from the file.
        val slice = slice().apply { limit(length) }
        val decoded = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(slice).toString()
        } catch (_: CharacterCodingException) { fail(StartupCodecFailure.INVALID_UTF8) }
        position(position() + length)
        return decoded
    }

    private fun ByteBuffer.requiredString(): String = string() ?: fail(StartupCodecFailure.INVALID_VALUE)
    private fun DataOutputStream.nullableLong(value: Long?) {
        writeByte(if (value == null) 0 else 1)
        if (value != null) writeLong(value)
    }
    private fun DataOutputStream.nullableDouble(value: Double?) {
        writeByte(if (value == null) 0 else 1)
        if (value != null) writeLong(java.lang.Double.doubleToRawLongBits(value))
    }
    private fun ByteBuffer.flag(): Boolean = when (get().toInt() and 255) {
        0 -> false
        1 -> true
        else -> fail(StartupCodecFailure.INVALID_VALUE)
    }
    private fun ByteBuffer.nullableLong(): Long? = if (flag()) long else null
    private fun ByteBuffer.nullableDouble(): Double? = if (flag()) java.lang.Double.longBitsToDouble(long) else null
    private fun fail(reason: StartupCodecFailure): Nothing = throw StartupObservationCodecException(reason)
}
