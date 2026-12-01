package com.example.shanji.dev.data

import com.example.shanji.dev.domain.track.*
import org.json.JSONArray
import org.json.JSONObject

/** Versioned snapshot; no recomputation or invented values when opening history. */
object SummaryCodec {
    private val requiredUnits = linkedMapOf("distance" to "m", "total_time" to "s", "moving_time" to "s",
        "average_moving_speed" to "m/s", "average_elapsed_speed" to "m/s", "minimum_altitude" to "m",
        "maximum_altitude" to "m", "elevation_gain" to "m")
    fun encode(value: TrackSummary): String = JSONObject().apply {
        put("format", 1)
        put("inputSha256", value.inputSha256)
        put("parserVersion", value.parserVersion)
        put("trackContractVersion", value.trackContractVersion)
        put("analyzerVersion", value.analyzerVersion)
        put("parameterSetVersion", value.parameterSetVersion)
        put("parametersJson", value.parametersJson)
        put("parametersHash", value.parametersHash)
        put("status", value.status.name)
        put("pointCount", value.pointCount)
        put("segmentCount", value.segmentCount)
        put("sourceTrackCount", value.sourceTrackCount)
        put("timeCoverage", value.timeCoverage)
        put("elevationCoverage", value.elevationCoverage)
        put("qualityFlags", JSONArray(value.qualityFlags.toList()))
        put("metrics", JSONObject().apply {
            value.metrics.forEach { (key, metric) -> put(key, JSONObject().apply {
                put("value", metric.value ?: JSONObject.NULL)
                put("unit", metric.unit)
                put("status", metric.status.name)
                put("missingReason", metric.missingReason ?: JSONObject.NULL)
                put("missingDetail", metric.missingDetail ?: JSONObject.NULL)
                put("quality", metric.quality)
                put("coverageRatio", metric.coverageRatio ?: JSONObject.NULL)
            }) }
        })
    }.toString()

    fun decode(text: String, requireCompleteMetrics: Boolean = false): TrackSummary {
        val obj = JSONObject(text)
        require(obj.getInt("format") == 1) { "Unsupported summary format" }
        val metrics = obj.getJSONObject("metrics")
        val absent = requiredUnits.keys.filterNot(metrics::has)
        require(!requireCompleteMetrics || absent.isEmpty()) { "Incomplete summary metrics" }
        // Previously accepted archives may lack metrics. Keep their values unknown so
        // history remains accessible without rewriting the saved summary or original GPX.
        absent.forEach { key -> metrics.put(key, JSONObject().apply {
            put("value", JSONObject.NULL)
            put("unit", requiredUnits.getValue(key))
            put("status", MetricStatus.MISSING.name)
            put("missingReason", "incomplete_source")
            put("missingDetail", "saved_summary_metric_missing")
            put("quality", "unknown")
            put("coverageRatio", JSONObject.NULL)
        }) }
        val flags = obj.getJSONArray("qualityFlags")
        return TrackSummary(obj.getString("inputSha256"), obj.getString("parserVersion"),
            obj.getString("trackContractVersion"), obj.getString("parametersJson"), obj.getString("parametersHash"),
            SummaryStatus.valueOf(obj.getString("status")), metrics.keys().asSequence().associateWith { key ->
                val m = metrics.getJSONObject(key)
                Metric(m.nullDouble("value"), m.getString("unit"), MetricStatus.valueOf(m.getString("status")),
                    m.nullString("missingReason"), m.nullString("missingDetail"), m.getString("quality"), m.nullDouble("coverageRatio"))
            }, obj.getInt("pointCount"), obj.getInt("segmentCount"), obj.getInt("sourceTrackCount"),
            obj.getDouble("timeCoverage"), obj.getDouble("elevationCoverage"),
            (0 until flags.length()).map { flags.getString(it) }.toSet(), obj.getString("analyzerVersion"), obj.getString("parameterSetVersion"))
    }

    private fun JSONObject.nullDouble(key: String): Double? = if (isNull(key)) null else getDouble(key)
    private fun JSONObject.nullString(key: String): String? = if (isNull(key)) null else getString(key)
}
