package com.example.shanji.dev.recording

import java.io.File
import java.security.MessageDigest
import kotlin.math.sqrt

/** Device force variability only. No walking/stationary verdict or position correction. */
internal data class MotionDiagnosticSnapshot(
    val state: String, val count: Int = 0, val spanMs: Long? = null,
    val lastAgeMs: Long? = null, val magnitudeStdDev: Double? = null,
    val magnitudeRange: Double? = null, val maxGapMs: Long? = null,
)

internal class AccelerationDiagnosticWindow {
    private data class Entry(val time: Long, val magnitude: Double)
    private val values = ArrayDeque<Entry>()
    private var lastSeen = -1L
    fun clear() { values.clear(); lastSeen = -1L }
    fun add(time: Long, received: Long, x: Double, y: Double, z: Double) {
        if (time < 0 || received < time || received-time > 2_000_000_000L ||
            time <= lastSeen || listOf(x,y,z).any { !it.isFinite() || kotlin.math.abs(it)>200 }) {
            values.clear(); return
        }
        lastSeen = time
        if (values.lastOrNull()?.let { time-it.time < 100_000_000L } == true) return
        values.addLast(Entry(time, sqrt(x*x+y*y+z*z)))
        while (values.size>128 || time-values.first().time>10_000_000_000L) values.removeFirst()
    }
    fun snapshot(observed: Long, received: Long): MotionDiagnosticSnapshot {
        if (observed<0 || received<observed || received-observed>10_000_000_000L) return MotionDiagnosticSnapshot("invalid_observation_time")
        // Future sensor events must never supply evidence for an older GPS observation.
        val selected = values.filter { it.time<=observed && observed-it.time<=10_000_000_000L }
        if (selected.isEmpty()) return MotionDiagnosticSnapshot("waiting")
        val age=observed-selected.last().time
        if (age>1_000_000_000L) return MotionDiagnosticSnapshot("stale")
        val span=selected.last().time-selected.first().time
        val gap=selected.zipWithNext { a,b -> b.time-a.time }.maxOrNull() ?: 0L
        if (selected.size<20 || span<1_900_000_000L) return MotionDiagnosticSnapshot("insufficient",selected.size,span/1_000_000,age/1_000_000)
        if (gap>500_000_000L) return MotionDiagnosticSnapshot("gappy",selected.size,span/1_000_000,age/1_000_000,maxGapMs=gap/1_000_000)
        val mean=selected.map { it.magnitude }.average()
        val variance=selected.map { (it.magnitude-mean)*(it.magnitude-mean) }.average()
        return MotionDiagnosticSnapshot("available",selected.size,span/1_000_000,age/1_000_000,
            sqrt(variance),selected.maxOf { it.magnitude }-selected.minOf { it.magnitude },gap/1_000_000)
    }
}

internal fun interface MotionDiagnosticListener { fun receive(time: Long, x: Double, y: Double, z: Double) }

/** Main-thread registration owner; old callbacks cannot populate a new epoch. */
internal class RecordingMotionDiagnostics(
    private val register: (MotionDiagnosticListener)->Boolean,
    private val unregister: (MotionDiagnosticListener)->Unit,
    private val now: ()->Long,
) {
    private val window=AccelerationDiagnosticWindow()
    private var listener: MotionDiagnosticListener?=null
    private var state="inactive"
    fun start() {
        stop(); state="waiting"
        val candidate=object:MotionDiagnosticListener {
            override fun receive(time:Long,x:Double,y:Double,z:Double) {
                if (listener===this) window.add(time,now(),x,y,z)
            }
        }
        listener=candidate
        if (!runCatching { register(candidate) }.getOrDefault(false)) {
            listener=null;window.clear();state="unavailable";runCatching { unregister(candidate) }
        }
    }
    fun stop() {
        val old=listener;listener=null;window.clear();state="inactive"
        if (old!=null) runCatching { unregister(old) }
    }
    fun snapshot(observed:Long,received:Long):MotionDiagnosticSnapshot =
        if (listener==null) MotionDiagnosticSnapshot(state) else window.snapshot(observed,received)
}

/** Separate bounded debug channel; failure never gates GPS/checkpoint persistence. */
internal class MotionDiagnosticLog(private val file:File,private val instanceToken:String,private val maxBytes:Int=64*1024) {
    init { require(maxBytes>=1024);require(instanceToken.matches(Regex("[0-9a-f]{32}"))) }
    fun append(session:String,registration:Long,observed:Long,value:MotionDiagnosticSnapshot):Boolean = runCatching {
        require(session.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
        require(registration>=0 && observed>=0)
        val token=MessageDigest.getInstance("SHA-256").digest(("shanji-diagnostic-session/v2:"+session).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        require(value.state in setOf("inactive","unavailable","waiting","stale","insufficient","gappy","available","invalid_observation_time"))
        fun n(v:Double?)=v?.takeIf { it.isFinite() && it>=0 }?.toString() ?: "null"
        val line="{\"version\":1,\"source\":\"accelerometer_magnitude\",\"instanceToken\":\"$instanceToken\",\"sessionToken\":\"$token\","+
            "\"registration\":$registration,\"observationElapsedNanos\":$observed,\"state\":\"${value.state}\",\"samples\":${value.count},"+
            "\"spanMs\":${value.spanMs},\"lastAgeMs\":${value.lastAgeMs},\"maxGapMs\":${value.maxGapMs},"+
            "\"magnitudeStdDevMps2\":${n(value.magnitudeStdDev)},\"magnitudeRangeMps2\":${n(value.magnitudeRange)},"+
            "\"stationaryVerified\":false,\"walkingVerified\":false,\"positionModified\":false}\n"
        val bytes=line.toByteArray(Charsets.UTF_8);check(bytes.size<=maxBytes)
        val parent=checkNotNull(file.parentFile);check(parent.isDirectory || parent.mkdirs())
        val previous=File(parent,"${file.name}.previous")
        if (file.length()>maxBytes) check(file.delete())
        if (previous.length()>maxBytes) check(previous.delete())
        if (file.length()>maxBytes-bytes.size) { check(!previous.exists() || previous.delete());check(file.renameTo(previous)) }
        file.appendBytes(bytes);true
    }.getOrDefault(false)
}
