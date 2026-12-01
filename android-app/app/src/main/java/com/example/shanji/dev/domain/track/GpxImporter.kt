package com.example.shanji.dev.domain.track

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

private const val GPX_NAMESPACE = "http://www.topografix.com/GPX/1/1"

/** Bounded input, event-based XML parsing, no writes and no external resource access. */
class GpxImporter(private val limits: ImportLimits = ImportLimits()) {
    fun parse(
        input: InputStream,
        sourceCrs: CoordinateSystem,
        originalName: String? = null,
        control: WorkControl = WorkControl(),
    ): ParseResult {
        if (sourceCrs != CoordinateSystem.WGS84) {
            throw GpxException(GpxErrorCode.COORDINATE_UNRESOLVED, "preflight")
        }
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            control.checkCancelled()
            val allowed = minOf(buffer.size.toLong(), limits.maxFileBytes.toLong() - output.size() + 1).toInt()
            val count = input.read(buffer, 0, allowed)
            if (count < 0) break
            if (count == 0) continue
            if (output.size().toLong() + count > limits.maxFileBytes) {
                throw GpxException(GpxErrorCode.FILE_TOO_LARGE, "preflight")
            }
            output.write(buffer, 0, count)
            control.onProgress(WorkPhase.READ, output.size())
        }
        val raw = output.toByteArray()
        if (raw.isEmpty()) throw GpxException(GpxErrorCode.EMPTY_FILE, "preflight")
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw))
                .toString().removePrefix("\uFEFF")
        } catch (_: CharacterCodingException) {
            throw GpxException(GpxErrorCode.UNSUPPORTED_ENCODING, "preflight")
        }
        if ('\u0000' in text) throw GpxException(GpxErrorCode.UNSUPPORTED_ENCODING, "preflight")
        val encoding = Regex("<\\?xml[^>]*encoding\\s*=\\s*['\"]([^'\"]+)['\"]", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)
        if (encoding != null && !encoding.replace("-", "").equals("utf8", ignoreCase = true)) {
            throw GpxException(GpxErrorCode.UNSUPPORTED_ENCODING, "preflight")
        }
        if (text.contains("<!DOCTYPE", true) || text.contains("<!ENTITY", true)) {
            throw GpxException(GpxErrorCode.UNSAFE_XML, "preflight")
        }
        control.checkCancelled()
        val handler = GpxHandler(limits, control)
        val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        reader.contentHandler = handler
        reader.errorHandler = handler
        // Defense in depth: the UTF-8 preflight already rejects every DTD/entity declaration.
        reader.entityResolver = handler
        try {
            reader.parse(InputSource(StringReader(text)))
        } catch (error: SAXException) {
            // SAX implementations may wrap exceptions raised by callbacks.
            val cause = error.exception ?: error.cause
            if (cause is GpxException) throw cause
            if (cause is java.util.concurrent.CancellationException) throw cause
            throw GpxException(GpxErrorCode.MALFORMED_XML)
        }
        control.checkCancelled()
        if (handler.pointCount == 0) throw GpxException(GpxErrorCode.NO_TRACK_POINTS)
        val digest = sha256(raw)
        val flags = handler.flags.toSet()
        val segments = handler.segments.toList()
        val name = originalName?.replace('\\', '/')?.substringAfterLast('/')
        val track = Track(digest, name, segments, handler.trackCount, flags)
        control.onProgress(WorkPhase.PARSE, handler.pointCount)
        return ParseResult(track, ImportReceipt(digest, raw.size, handler.pointCount,
            segments.size, handler.trackCount, flags))
    }
}

private class GpxHandler(private val limits: ImportLimits, private val control: WorkControl) : DefaultHandler() {
    val segments = mutableListOf<TrackSegment>()
    val flags = linkedSetOf<String>()
    var trackCount = 0
    var pointCount = 0
    private var segmentCount = 0
    private var segmentIndex = -1
    private var points = mutableListOf<TrackPoint>()
    private val path = mutableListOf<String>()
    private var coordinate: Wgs84Coordinate? = null
    private var elevationRaw: String? = null
    private var timeRaw: String? = null
    private var pressureRaw: String? = null
    private var field: String? = null
    private val fieldText = StringBuilder()
    private var previousTime: java.time.Instant? = null

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
        throw GpxException(GpxErrorCode.UNSAFE_XML)
    override fun error(e: SAXParseException) { throw e }
    override fun fatalError(e: SAXParseException) { throw e }

    override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
        control.checkCancelled()
        path += if (uri == GPX_NAMESPACE) localName else "#foreign"
        if (path.size > limits.maxXmlDepth) throw GpxException(GpxErrorCode.XML_DEPTH_EXCEEDED)
        if (path.size == 1 && (path[0] != "gpx" || attributes.getValue("version") != "1.1")) {
            throw GpxException(GpxErrorCode.UNSUPPORTED_GPX_VERSION)
        }
        if (uri == PRESSURE_GPX_NAMESPACE && localName == "pressure_hpa" &&
            path.dropLast(1).joinToString("/") == "gpx/trk/trkseg/trkpt/extensions") {
            field = "pressure_hpa"
            fieldText.setLength(0)
        }
        when (path.joinToString("/")) {
            "gpx/trk" -> {
                trackCount++
                if (trackCount > limits.maxTracks) throw GpxException(GpxErrorCode.TRACK_LIMIT_EXCEEDED)
                if (trackCount > 1) flags += "MULTIPLE_SOURCE_TRACKS"
                segmentIndex = -1
            }
            "gpx/wpt" -> flags += "WAYPOINTS_IGNORED"
            "gpx/rte" -> flags += "ROUTES_IGNORED"
            "gpx/trk/trkseg" -> {
                segmentIndex++
                segmentCount++
                if (segmentCount > limits.maxSegments) throw GpxException(GpxErrorCode.SEGMENT_LIMIT_EXCEEDED)
                points = mutableListOf()
            }
            "gpx/trk/trkseg/trkpt" -> {
                pointCount++
                if (pointCount > limits.maxPoints) throw GpxException(GpxErrorCode.POINT_LIMIT_EXCEEDED)
                val lat = attributes.getValue("lat")?.toDoubleOrNull()
                val lon = attributes.getValue("lon")?.toDoubleOrNull()
                if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite() ||
                    lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                    throw GpxException(GpxErrorCode.INVALID_COORDINATE)
                }
                coordinate = Wgs84Coordinate(lat, lon)
                elevationRaw = null
                timeRaw = null
                pressureRaw = null
            }
            "gpx/trk/trkseg/trkpt/ele", "gpx/trk/trkseg/trkpt/time" -> {
                field = localName
                fieldText.setLength(0)
            }
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        control.checkCancelled()
        if (field != null && (path.size == 5 || field == "pressure_hpa" && path.size == 6)) fieldText.append(ch, start, length)
    }

    override fun endElement(uri: String, localName: String, qName: String) {
        if (uri == PRESSURE_GPX_NAMESPACE && localName == "pressure_hpa" && path.size == 6 && field == "pressure_hpa") {
            if (pressureRaw == null) pressureRaw = fieldText.toString()
            field = null
        }
        when (path.joinToString("/")) {
            "gpx/trk/trkseg/trkpt/ele" -> { if (elevationRaw == null) elevationRaw = fieldText.toString(); field = null }
            "gpx/trk/trkseg/trkpt/time" -> { if (timeRaw == null) timeRaw = fieldText.toString(); field = null }
            "gpx/trk/trkseg/trkpt" -> finishPoint()
            "gpx/trk/trkseg" -> {
                if (points.isEmpty()) flags += "EMPTY_SEGMENT_IGNORED"
                else {
                    if (points.size == 1) flags += "SINGLE_POINT_SEGMENT"
                    segments += TrackSegment(trackCount - 1, segmentIndex, segments.size, points.toList())
                }
            }
        }
        path.removeAt(path.lastIndex)
    }

    private fun finishPoint() {
        val elevationText = elevationRaw?.trim()?.takeIf { it.isNotEmpty() }
        val elevation = elevationText?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val elevationStatus = when { elevationText == null -> SourceStatus.SOURCE_MISSING
            elevation == null -> SourceStatus.SOURCE_INVALID; else -> SourceStatus.KNOWN }
        val timeText = timeRaw?.trim()?.takeIf { it.isNotEmpty() }
        val time = try { timeText?.let { OffsetDateTime.parse(it).toInstant().truncatedTo(ChronoUnit.MILLIS) } }
            catch (_: java.time.DateTimeException) { null }
        val timeStatus = when { timeText == null -> SourceStatus.SOURCE_MISSING
            time == null -> SourceStatus.SOURCE_INVALID; else -> SourceStatus.KNOWN }
        val pointFlags = linkedSetOf<String>()
        if (elevationStatus != SourceStatus.KNOWN) pointFlags += if (elevation == null && elevationText != null) "ELEVATION_INVALID" else "ELEVATION_MISSING"
        if (timeStatus != SourceStatus.KNOWN) pointFlags += if (time == null && timeText != null) "TIME_INVALID" else "TIME_MISSING"
        val previous = points.lastOrNull()
        if (previous != null) {
            if (previous.coordinate == coordinate && previous.recordedAt == time) pointFlags += "DUPLICATE_SAMPLE"
            if (time != null && time == previous.recordedAt && previous.coordinate != coordinate) {
                pointFlags += "ZERO_DURATION_WITH_DISPLACEMENT"
            }
        }
        if (time != null) {
            if (previousTime != null && time < previousTime) pointFlags += "NON_MONOTONIC_TIME"
            previousTime = time
        }
        flags += pointFlags
        points += TrackPoint(pointCount - 1, trackCount - 1, segmentIndex, points.size,
            checkNotNull(coordinate), elevation, elevationStatus, time, timeText, timeStatus, pointFlags.toSet(),
            pressureHpa = pressureRaw?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it in 300.0..1100.0 })
        if (pointCount % 256 == 0) control.onProgress(WorkPhase.PARSE, pointCount)
    }
}
