package com.example.shanji.dev.community

import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.GpxImporter
import com.example.shanji.dev.domain.track.ImportLimits
import com.example.shanji.dev.domain.track.RouteElevationAnalysis
import com.example.shanji.dev.domain.track.Track
import com.example.shanji.dev.domain.track.TrackPoint
import com.example.shanji.dev.domain.track.sha256
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import kotlin.math.abs
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

/** A detached publication copy. Its analysis is parsed from exactly its defensive-copy bytes. */
class PublicationCopy private constructor(bytes: ByteArray, track: Track) {
    private val bytes = bytes.copyOf()
    val content: ByteArray get() = bytes.copyOf()
    val sha256: String = sha256(this.bytes)
    val pointCount: Int = track.pointCount
    val segmentCount: Int = track.segments.size
    val analysis: RouteElevationAnalysis = RouteElevationAnalysis.build(track)

    companion object {
        internal fun fromChecked(bytes: ByteArray, track: Track) = PublicationCopy(bytes, track)
    }
}

/** No network, database, or source writes. This point-count trim is not an anonymity guarantee. */
object PublicationCopies {
    const val MAX_BYTES = 1024 * 1024
    const val MAX_POINTS = 20_000
    private const val NS = "http://www.topografix.com/GPX/1/1"
    private const val CREATOR = "Shanji publication copy"
    private val limits = ImportLimits(maxFileBytes = MAX_BYTES, maxPoints = MAX_POINTS,
        maxTracks = MAX_POINTS, maxSegments = MAX_POINTS, maxXmlDepth = 32)

    fun clean(raw: ByteArray, trimStart: Int = 1, trimEnd: Int = 1): PublicationCopy {
        require(trimStart in 0..MAX_POINTS && trimEnd in 0..MAX_POINTS) { "publication_invalid_trim" }
        val source = raw.copyOf()
        val track = parse(source, strict = false)
        val retained = mutableListOf<List<TrackPoint>>()
        fun finish(fragment: List<TrackPoint>) {
            if (fragment.size >= 2 && fragment.drop(1).any { it.coordinate != fragment.first().coordinate }) {
                retained += fragment.toList()
            }
        }
        for (group in track.segments.groupBy { it.trackIndex }.values) {
            val total = group.sumOf { it.points.size }
            var sourceIndex = 0
            for (segment in group) {
                var fragment = mutableListOf<TrackPoint>()
                for (point in segment.points) {
                    val keep = sourceIndex >= trimStart && sourceIndex < total - trimEnd
                    sourceIndex++
                    if (!keep) {
                        finish(fragment)
                        fragment = mutableListOf()
                        continue
                    }
                    val previous = fragment.lastOrNull()
                    if (previous != null && abs(point.coordinate.longitudeDeg - previous.coordinate.longitudeDeg) > 180.0) {
                        finish(fragment)
                        fragment = mutableListOf()
                    }
                    fragment += point
                }
                finish(fragment)
            }
        }
        require(retained.isNotEmpty()) { "publication_no_usable_geometry" }
        val text = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
            append("<gpx xmlns=\"$NS\" version=\"1.1\" creator=\"$CREATOR\"><trk>")
            for (segment in retained) {
                append("<trkseg>")
                for (point in segment) {
                    append("<trkpt lat=\"").append(point.coordinate.latitudeDeg).append("\" lon=\"")
                        .append(point.coordinate.longitudeDeg).append("\">")
                    point.elevationM?.let { append("<ele>").append(it).append("</ele>") }
                    append("</trkpt>")
                }
                append("</trkseg>")
            }
            append("</trk></gpx>")
        }
        val content = text.toByteArray(Charsets.UTF_8)
        require(content.size <= MAX_BYTES) { "publication_output_too_large" }
        // Reparse the actual copy; private input times and metadata never enter its analysis.
        return verifiedServerCopy(content, sha256(content))
    }

    /** Preserve the server's exact bytes; independently reject fields outside the publication whitelist. */
    fun verifiedServerCopy(content: ByteArray, expectedSha256: String): PublicationCopy {
        val bytes = content.copyOf()
        require(expectedSha256.matches(Regex("[0-9a-f]{64}")) && sha256(bytes) == expectedSha256) {
            "publication_hash_mismatch"
        }
        val track = parse(bytes, strict = true)
        require(track.segments.isNotEmpty() && track.segments.all { segment ->
            segment.points.size >= 2 && segment.points.drop(1).any { it.coordinate != segment.points.first().coordinate } &&
                segment.points.zipWithNext().all { (a, b) -> abs(a.coordinate.longitudeDeg - b.coordinate.longitudeDeg) <= 180.0 }
        }) { "publication_no_usable_geometry" }
        require("EMPTY_SEGMENT_IGNORED" !in track.qualityFlags) { "publication_empty_segment" }
        return PublicationCopy.fromChecked(bytes, track)
    }

    private fun parse(bytes: ByteArray, strict: Boolean): Track {
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES) { "publication_size_limit" }
        // Existing importer performs strict UTF-8, DTD/entity rejection and GPX resource preflight.
        val track = GpxImporter(limits).parse(bytes.inputStream(), CoordinateSystem.WGS84).track
        require("ROUTES_IGNORED" !in track.qualityFlags) { "publication_tracks_only" }
        val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        if (strict) require("<!--" !in text && "<![CDATA[" !in text) { "publication_private_xml" }
        val handler = PublicationStructure(strict)
        val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        reader.contentHandler = handler
        reader.errorHandler = handler
        reader.entityResolver = handler
        reader.parse(InputSource(StringReader(text)))
        return track
    }

    private class PublicationStructure(private val strict: Boolean) : DefaultHandler() {
        private val path = mutableListOf<String>()
        private var elements = 0
        private var elevationCount = 0
        private val elevationText = StringBuilder()
        private val elevationPath = listOf("gpx", "trk", "trkseg", "trkpt", "ele")
        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            throw IllegalArgumentException("publication_unsafe_xml")
        override fun error(e: SAXParseException) { throw e }
        override fun fatalError(e: SAXParseException) { throw e }
        override fun processingInstruction(target: String?, data: String?) {
            require(!strict) { "publication_private_xml" }
        }
        override fun startPrefixMapping(prefix: String, uri: String) {
            if (strict) require(prefix.isEmpty() && uri == NS) { "publication_private_namespace" }
        }
        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            path += if (uri == NS) localName else "#foreign"
            elements++
            require(elements <= 100_000 && path.size <= 32) { "publication_resource_limit" }
            if (strict) {
                require(uri == NS && when (path.joinToString("/")) {
                    "gpx", "gpx/trk", "gpx/trk/trkseg", "gpx/trk/trkseg/trkpt", "gpx/trk/trkseg/trkpt/ele" -> true
                    else -> false
                }) { "publication_private_field" }
                val allowed = when (path.size) { 1 -> setOf("version", "creator"); 4 -> setOf("lat", "lon"); else -> emptySet() }
                for (index in 0 until attributes.length) {
                    require(attributes.getURI(index).isEmpty() && attributes.getLocalName(index) in allowed) { "publication_private_attribute" }
                }
                if (path.size == 1) require(attributes.getValue("version") == "1.1" &&
                    attributes.getValue("creator").let { it == null || it == CREATOR }) { "publication_private_attribute" }
            }
            if (path == listOf("gpx", "trk", "trkseg", "trkpt")) elevationCount = 0
            if (path == elevationPath) {
                elevationCount++
                require(elevationCount == 1) { "publication_duplicate_elevation" }
                elevationText.setLength(0)
            }
        }
        override fun characters(ch: CharArray, start: Int, length: Int) {
            val value = String(ch, start, length)
            if (path == elevationPath) elevationText.append(value)
            else if (strict) require(value.isBlank()) { "publication_private_text" }
        }
        override fun endElement(uri: String, localName: String, qName: String) {
            if (path == elevationPath) require(elevationText.toString().trim().toDoubleOrNull()?.isFinite() == true) {
                "publication_invalid_elevation"
            }
            path.removeAt(path.lastIndex)
        }
    }
}
