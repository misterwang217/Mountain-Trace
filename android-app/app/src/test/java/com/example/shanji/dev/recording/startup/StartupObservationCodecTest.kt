package com.example.shanji.dev.recording.startup

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

/** Synthetic payloads only; round-trip preservation never establishes physical accuracy. */
class StartupObservationCodecTest {
    private val codec = StartupObservationCodec
    private fun window() = StartupWindowToken("s", 7, 2, 11, 22, 33, 44)
    private fun minimal() = StartupObservation(StartupObservationIdentity("s", 7, 13), -2,
        null, -55, null, null, null, null, false, StartupInputDisposition.INVALID)
    private fun failure(reason: StartupCodecFailure, action: () -> Any?) {
        val result = assertThrows(StartupObservationCodecException::class.java) { action() }
        assertEquals(reason, result.reason)
    }
    private fun bits(value: Double?) = value?.let { java.lang.Double.doubleToRawLongBits(it) }

    @Test fun windowPreservesAllFourSeparateClocksAndIdentity() {
        val token = window().copy(sessionId = "session-中文-🌲", registrationEpoch = Long.MAX_VALUE,
            segmentIndex = Int.MAX_VALUE, deadlineElapsedNanos = Long.MAX_VALUE)
        assertEquals(token, codec.decodeWindow(codec.encodeWindow(token)))
    }
    @Test fun observationRoundTripKeepsUtf8IdentityAllFactsAndIndependentClocks() {
        val row = minimal().copy(identity = StartupObservationIdentity("session-路线🌲", 29, Long.MAX_VALUE),
            observedElapsedNanos = 101, receivedElapsedNanos = 202, latitudeDeg = 23.5, longitudeDeg = 113.5,
            provider = "GPS-卫星🌲", reportedAccuracyMeters = 2.5, isMock = true,
            disposition = StartupInputDisposition.REJECTED, sourceReason = "原始拒绝原因", observedAtUtcMillis = 303,
            receivedAtUtcMillis = 404)
        assertEquals(row, codec.decodeObservation(codec.encodeObservation(row)))
        assertEquals(Long.MAX_VALUE, codec.decodeObservation(codec.encodeObservation(row)).identity.ordinal)
    }
    @Test fun nullsAndInvalidSourceFactsAreKeptWithoutAdmissionOrCalibration() {
        val row = minimal().copy(segmentIndex = Int.MIN_VALUE, observedElapsedNanos = Long.MIN_VALUE,
            receivedElapsedNanos = Long.MIN_VALUE, latitudeDeg = 1234.0, longitudeDeg = -9999.0,
            reportedAccuracyMeters = -7.0, provider = "", sourceReason = "", observedAtUtcMillis = -1,
            receivedAtUtcMillis = Long.MIN_VALUE)
        assertEquals(row, codec.decodeObservation(codec.encodeObservation(row)))
        assertEquals(minimal(), codec.decodeObservation(codec.encodeObservation(minimal())))
    }
    @Test fun rawNaNPayloadsSignedZeroAndInfinitySurviveExactly() {
        val patterns = listOf(0x7ff8000000000001L, 0x7ff000000000002aL,
            Long.MIN_VALUE, 0L, 0x7ff0000000000000L, -0x0010000000000000L)
        for (pattern in patterns) {
            val value = java.lang.Double.longBitsToDouble(pattern)
            val row = minimal().copy(latitudeDeg = value, longitudeDeg = value, reportedAccuracyMeters = value)
            val restored = codec.decodeObservation(codec.encodeObservation(row))
            assertEquals(pattern, bits(restored.latitudeDeg))
            assertEquals(pattern, bits(restored.longitudeDeg))
            assertEquals(pattern, bits(restored.reportedAccuracyMeters))
        }
    }
    @Test fun allDispositionsRoundTripAsExplicitStableValues() {
        for (disposition in StartupInputDisposition.entries) {
            val row = minimal().copy(disposition = disposition)
            assertEquals(row, codec.decodeObservation(codec.encodeObservation(row)))
        }
    }
    @Test fun unsupportedVersionIsRejectedForBothPayloadTypes() {
        val token = codec.encodeWindow(window()).also { it[4] = 2 }
        val row = codec.encodeObservation(minimal()).also { it[4] = 127 }
        failure(StartupCodecFailure.UNSUPPORTED_VERSION) { codec.decodeWindow(token) }
        failure(StartupCodecFailure.UNSUPPORTED_VERSION) { codec.decodeObservation(row) }
    }
    @Test fun unknownTypeWrongPayloadAndMagicAreRejected() {
        failure(StartupCodecFailure.WRONG_TYPE) { codec.decodeWindow(codec.encodeObservation(minimal())) }
        failure(StartupCodecFailure.WRONG_TYPE) { codec.decodeObservation(codec.encodeWindow(window())) }
        failure(StartupCodecFailure.WRONG_TYPE) {
            codec.decodeWindow(codec.encodeWindow(window()).also { it[5] = 99 })
        }
        failure(StartupCodecFailure.BAD_HEADER) {
            codec.decodeWindow(codec.encodeWindow(window()).also { it[0] = 0 })
        }
    }
    @Test fun unknownDispositionDoesNotSilentlyDefault() {
        // Minimal identity is one ASCII byte; all preceding optionals are absent.
        val bytes = codec.encodeObservation(minimal()).also { it[48] = 99 }
        failure(StartupCodecFailure.UNKNOWN_ENUM) { codec.decodeObservation(bytes) }
    }
    @Test fun invalidUtf8IsRejectedOnDecodeAndEncode() {
        val bytes = codec.encodeWindow(window()).also { it[10] = 0x80.toByte() }
        failure(StartupCodecFailure.INVALID_UTF8) { codec.decodeWindow(bytes) }
        failure(StartupCodecFailure.INVALID_UTF8) {
            codec.encodeObservation(minimal().copy(provider = String(charArrayOf(0xd800.toChar()))))
        }
    }
    @Test fun stringLengthIsValidatedBeforeReadingOrAllocating() {
        val token = codec.encodeWindow(window())
        failure(StartupCodecFailure.INVALID_VALUE) {
            codec.decodeWindow(token.copyOf().also { ByteBuffer.wrap(it).putInt(6, -2) })
        }
        failure(StartupCodecFailure.BUDGET_EXCEEDED) {
            codec.decodeWindow(token.copyOf().also { ByteBuffer.wrap(it).putInt(6, Int.MAX_VALUE) })
        }
        failure(StartupCodecFailure.TRUNCATED) {
            codec.decodeWindow(token.copyOf().also { ByteBuffer.wrap(it).putInt(6, 4000) })
        }
        failure(StartupCodecFailure.INVALID_VALUE) {
            codec.decodeWindow(token.copyOf().also { ByteBuffer.wrap(it).putInt(6, -1) })
        }
    }
    @Test fun everyIncompletePrefixFailsWithoutInventingARecord() {
        val token = codec.encodeWindow(window())
        for (end in 0 until token.size) {
            failure(StartupCodecFailure.TRUNCATED) { codec.decodeWindow(token.copyOf(end)) }
        }
        val row = codec.encodeObservation(minimal())
        for (end in 0 until row.size) {
            failure(StartupCodecFailure.TRUNCATED) { codec.decodeObservation(row.copyOf(end)) }
        }
    }
    @Test fun trailingBytesAreRejectedForBothPayloadTypes() {
        failure(StartupCodecFailure.TRAILING_BYTES) { codec.decodeWindow(codec.encodeWindow(window()) + byteArrayOf(0)) }
        failure(StartupCodecFailure.TRAILING_BYTES) {
            codec.decodeObservation(codec.encodeObservation(minimal()) + byteArrayOf(0))
        }
    }
    @Test fun incomingPayloadAndEncodedStringBudgetsAreBounded() {
        failure(StartupCodecFailure.BUDGET_EXCEEDED) { codec.decodeWindow(ByteArray(16385)) }
        failure(StartupCodecFailure.BUDGET_EXCEEDED) { codec.decodeObservation(ByteArray(16385)) }
        failure(StartupCodecFailure.BUDGET_EXCEEDED) {
            codec.encodeObservation(minimal().copy(provider = "a".repeat(4097)))
        }
        failure(StartupCodecFailure.BUDGET_EXCEEDED) {
            codec.encodeObservation(minimal().copy(sourceReason = "中".repeat(1366)))
        }
    }
    @Test fun exactByteBudgetStringsRoundTripAndStayBelowPayloadLimit() {
        val row = minimal().copy(provider = "a".repeat(4096), sourceReason = "中".repeat(1365) + "a")
        val bytes = codec.encodeObservation(row)
        assertTrue(bytes.size < StartupObservationCodec.MAX_PAYLOAD_BYTES)
        assertEquals(row, codec.decodeObservation(bytes))
    }
    @Test fun invalidFlagsAndContractIdentityTokenValuesAreRejected() {
        failure(StartupCodecFailure.INVALID_VALUE) {
            codec.decodeObservation(codec.encodeObservation(minimal()).also { it[31] = 2 })
        }
        failure(StartupCodecFailure.INVALID_VALUE) {
            codec.decodeObservation(codec.encodeObservation(minimal()).also { it[47] = 2 })
        }
        failure(StartupCodecFailure.INVALID_VALUE) {
            codec.decodeObservation(codec.encodeObservation(minimal()).also { ByteBuffer.wrap(it).putLong(11, -1) })
        }
        failure(StartupCodecFailure.INVALID_VALUE) {
            codec.decodeWindow(codec.encodeWindow(window()).also { ByteBuffer.wrap(it).putInt(19, -1) })
        }
        // A valid UTF-8 string can still violate the existing 128-character session identity contract.
        val output = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(output).use {
            it.write(codec.encodeWindow(window()).copyOf(6)); it.writeInt(129); it.write(ByteArray(129) { 97 })
            it.writeLong(1); it.writeInt(0); it.writeLong(0); it.writeLong(0); it.writeLong(0); it.writeLong(1)
        }
        failure(StartupCodecFailure.INVALID_VALUE) { codec.decodeWindow(output.toByteArray()) }
    }
}
