package com.livechase.app

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.osmdroid.util.GeoPoint
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class Phase { IDLE, COUNTDOWN, CHASE, ENDED }
enum class Outcome { WIN, LOSE, QUIT }

data class Pt(val lat: Double, val lng: Double, val t: Long)

data class RunResult(
    val outcome: Outcome,
    val km: Double,
    val timeMs: Long,
    val avgKmh: Double,
    val newBest: Boolean
)

data class UiState(
    val phase: Phase = Phase.IDLE,
    val gpsText: String = "Finding GPS…",
    val hasFix: Boolean = false,
    val user: GeoPoint? = null,
    val chaser: GeoPoint? = null,
    val finish: GeoPoint? = null,
    val placingFlag: Boolean = false,
    val follow: Boolean = true,
    val bearing: Float = 0f,
    val trail: List<GeoPoint> = emptyList(),
    val distM: Double = 0.0,
    val elapsedMs: Long = 0L,
    val speedKmh: Double = 0.0,
    val countdown: Int = 0,
    val gapM: Int = 0,
    val delay: Int = 10,
    val minSpeed: Int = 5,
    val bestKm: Double = 0.0,
    val result: RunResult? = null,
    val showResult: Boolean = false,
    val recenterTick: Int = 0,
    val fitTick: Int = 0
)

fun haversine(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val r = 6371000.0
    val p1 = Math.toRadians(lat1)
    val p2 = Math.toRadians(lat2)
    val dp = p2 - p1
    val dl = Math.toRadians(lng2 - lng1)
    val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
    return 2 * r * atan2(sqrt(a), sqrt(1 - a))
}

class GameViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("livechase", Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(
        UiState(
            delay = prefs.getInt("delay", 10),
            minSpeed = prefs.getInt("minSpeed", 5),
            bestKm = prefs.getFloat("bestKm", 0f).toDouble()
        )
    )
    val ui: StateFlow<UiState> = _ui.asStateFlow()
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)

    private val route = ArrayList<Pt>()
    private var lastPt: Pt? = null
    private var startMs = 0L
    private var prevFix: GeoPoint? = null
    private var bearing = 0f
    private var chIdx = 0
    private var chF = 0.0
    private var vibClose = false

    private var countdownJob: Job? = null
    private var chaseJob: Job? = null
    private var tickerJob: Job? = null
    private var locating = false

    private fun say(msg: String) { messages.tryEmit(msg) }

    // ---------------------------------------------------------------- location

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) { onFix(location) }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {
            _ui.update { it.copy(gpsText = "Finding GPS…") }
        }
        override fun onProviderDisabled(provider: String) {
            _ui.update { it.copy(gpsText = "GPS is off") }
            say("Turn on location (GPS) to play")
        }
    }

    @SuppressLint("MissingPermission")
    fun startLocation() {
        if (locating) return
        val lm = getApplication<Application>().getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                _ui.update { it.copy(gpsText = "GPS is off") }
                say("Turn on location (GPS) to play")
            }
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
            locating = true
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let {
                if (System.currentTimeMillis() - it.time < 30_000) onFix(it)
            }
        } catch (e: SecurityException) {
            onPermissionDenied()
        } catch (e: IllegalArgumentException) {
            _ui.update { it.copy(gpsText = "No GPS on this device") }
        }
    }

    fun onPermissionDenied() {
        _ui.update { it.copy(gpsText = "Location permission needed") }
        say("Allow location access to play")
    }

    private fun onFix(loc: Location) {
        val s = _ui.value
        if (loc.hasAccuracy() && loc.accuracy > 50f && s.user != null) return
        val ll = GeoPoint(loc.latitude, loc.longitude)
        val now = System.currentTimeMillis()

        var b = s.bearing
        val prev = prevFix
        if (prev == null) prevFix = ll
        else if (haversine(prev.latitude, prev.longitude, ll.latitude, ll.longitude) > 2.0) {
            b = smoothBearing(bearingBetween(prev, ll))
            prevFix = ll
        }
        val acc = if (loc.hasAccuracy()) "GPS ±${loc.accuracy.roundToInt()} m" else "GPS"
        _ui.update { it.copy(user = ll, hasFix = true, bearing = b, gpsText = acc) }

        val phase = _ui.value.phase
        if (phase == Phase.COUNTDOWN || phase == Phase.CHASE) {
            record(ll, if (loc.hasSpeed()) loc.speed else null, now)
        }
        if (phase == Phase.CHASE) {
            val f = _ui.value.finish
            if (f != null && haversine(ll.latitude, ll.longitude, f.latitude, f.longitude) < 12.0) endRun(Outcome.WIN)
        }
    }

    private fun bearingBetween(a: GeoPoint, b: GeoPoint): Float {
        val p1 = Math.toRadians(a.latitude); val p2 = Math.toRadians(b.latitude)
        val dl = Math.toRadians(b.longitude - a.longitude)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0).toFloat()
    }

    private fun smoothBearing(target: Float): Float {
        var diff = target - bearing
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f
        bearing = (bearing + diff * 0.3f + 360f) % 360f
        return bearing
    }

    private fun record(ll: GeoPoint, speedMps: Float?, now: Long) {
        val last = lastPt
        if (last == null) {
            route.add(Pt(ll.latitude, ll.longitude, now))
            lastPt = Pt(ll.latitude, ll.longitude, now)
            startMs = now
            _ui.update { it.copy(trail = listOf(ll)) }
            return
        }
        val d = haversine(last.lat, last.lng, ll.latitude, ll.longitude)
        val dt = (now - last.t) / 1000.0
        val moved = d >= 1.5
        if (!moved && dt < 2.0) return
        val speed = when {
            !moved -> 0.0
            speedMps != null -> speedMps * 3.6
            dt > 0 -> d / dt * 3.6
            else -> 0.0
        }
        val p = Pt(ll.latitude, ll.longitude, now)
        route.add(p)
        lastPt = p
        _ui.update {
            it.copy(
                distM = it.distM + if (moved) d else 0.0,
                speedKmh = speed,
                trail = if (moved) it.trail + ll else it.trail
            )
        }
    }

    // ---------------------------------------------------------------- settings / buttons

    fun setDelay(v: Int) {
        prefs.edit().putInt("delay", v).apply()
        _ui.update { it.copy(delay = v) }
    }

    fun setMinSpeed(v: Int) {
        prefs.edit().putInt("minSpeed", v).apply()
        _ui.update { it.copy(minSpeed = v) }
    }

    fun toggleFollow() {
        _ui.update { it.copy(follow = !it.follow, recenterTick = if (!it.follow) it.recenterTick + 1 else it.recenterTick) }
    }

    fun onUserPanned() {
        _ui.update { if (it.follow && !it.placingFlag) it.copy(follow = false) else it }
    }

    fun recenter() { _ui.update { it.copy(recenterTick = it.recenterTick + 1) } }

    fun toggleFlag() {
        val s = _ui.value
        if (s.phase != Phase.IDLE) return
        if (s.finish != null) {
            _ui.update { it.copy(finish = null, placingFlag = false) }
            say("Finish flag removed")
        } else if (s.placingFlag) {
            _ui.update { it.copy(placingFlag = false, follow = true) }
        } else {
            _ui.update { it.copy(placingFlag = true, follow = false) }
            say("Tap the map to place the finish flag")
        }
    }

    /** Returns true if the tap was consumed. */
    fun onMapTap(p: GeoPoint): Boolean {
        val s = _ui.value
        if (!s.placingFlag || s.phase != Phase.IDLE) return false
        _ui.update { it.copy(finish = p, placingFlag = false, follow = true, recenterTick = it.recenterTick + 1) }
        say("Finish flag placed – reach it before you're caught!")
        return true
    }

    // ---------------------------------------------------------------- game flow

    fun startRun() {
        val s = _ui.value
        val user = s.user
        if (user == null) { say("Waiting for GPS fix…"); return }
        if (s.phase != Phase.IDLE) return
        route.clear(); lastPt = null; startMs = 0L
        _ui.update {
            it.copy(
                phase = Phase.COUNTDOWN, placingFlag = false, follow = true, trail = emptyList(),
                distM = 0.0, elapsedMs = 0L, speedKmh = 0.0, countdown = it.delay, chaser = null,
                gapM = 0, showResult = false, result = null, recenterTick = it.recenterTick + 1
            )
        }
        record(user, null, System.currentTimeMillis())
        buzz(0, 80)

        tickerJob?.cancel()
        tickerJob = viewModelScope.launch {
            while (isActive) {
                if (startMs > 0) _ui.update { it.copy(elapsedMs = System.currentTimeMillis() - startMs) }
                delay(250)
            }
        }
        countdownJob?.cancel()
        countdownJob = viewModelScope.launch {
            var r = s.delay
            while (r > 0) {
                _ui.update { it.copy(countdown = r) }
                delay(1000)
                r--
            }
            beginChase()
        }
    }

    private fun beginChase() {
        if (route.size < 2) {
            say("You need to move during the head start – try again!")
            resetGame()
            return
        }
        chIdx = 0; chF = 0.0; vibClose = false
        _ui.update { it.copy(phase = Phase.CHASE, countdown = 0, chaser = GeoPoint(route[0].lat, route[0].lng)) }
        buzz(0, 200)
        chaseJob?.cancel()
        chaseJob = viewModelScope.launch {
            var last = System.nanoTime()
            while (isActive) {
                delay(50)
                val now = System.nanoTime()
                val dt = min((now - last) / 1e9, 0.25)
                last = now
                moveChaser(dt)
                checkCatch()
            }
        }
    }

    private fun moveChaser(dt: Double) {
        val minMps = _ui.value.minSpeed / 3.6
        var left = dt
        while (left > 0 && chIdx < route.size - 1) {
            val a = route[chIdx]
            val b = route[chIdx + 1]
            val len = haversine(a.lat, a.lng, b.lat, b.lng)
            if (len < 0.05) { chIdx++; chF = 0.0; continue }
            val ut = (b.t - a.t) / 1000.0
            val v = max(if (ut > 0) len / ut else 0.0, minMps)
            if (v < 0.05) break
            val need = (1 - chF) * len / v
            if (left >= need) { left -= need; chIdx++; chF = 0.0 }
            else { chF += left * v / len; left = 0.0 }
        }
        val pos = if (chIdx < route.size - 1) {
            val a = route[chIdx]; val b = route[chIdx + 1]
            GeoPoint(a.lat + (b.lat - a.lat) * chF, a.lng + (b.lng - a.lng) * chF)
        } else {
            val e = route.last(); GeoPoint(e.lat, e.lng)
        }
        _ui.update { it.copy(chaser = pos) }
    }

    private fun checkCatch() {
        val s = _ui.value
        val u = s.user ?: return
        val c = s.chaser ?: return
        val d = haversine(u.latitude, u.longitude, c.latitude, c.longitude)
        if (d < 25 && !vibClose) { vibClose = true; buzz(0, 100, 80, 100, 80, 100) }
        else if (d >= 25) vibClose = false
        _ui.update { it.copy(gapM = d.roundToInt()) }
        if (d < 6.0) endRun(Outcome.LOSE)
    }

    fun giveUp() {
        when (_ui.value.phase) {
            Phase.COUNTDOWN -> { resetGame(); say("Run cancelled") }
            Phase.CHASE -> endRun(Outcome.QUIT)
            else -> {}
        }
    }

    private fun endRun(outcome: Outcome) {
        if (_ui.value.phase != Phase.CHASE) return
        chaseJob?.cancel(); countdownJob?.cancel(); tickerJob?.cancel()
        val s = _ui.value
        val elapsed = System.currentTimeMillis() - startMs
        val km = s.distM / 1000.0
        val avg = if (elapsed > 0) km / (elapsed / 3_600_000.0) else 0.0
        val newBest = km > s.bestKm && km > 0.01
        val best = if (newBest) km else s.bestKm
        if (newBest) prefs.edit().putFloat("bestKm", km.toFloat()).apply()
        _ui.update {
            it.copy(
                phase = Phase.ENDED, elapsedMs = elapsed, bestKm = best, showResult = true,
                result = RunResult(outcome, km, elapsed, avg, newBest)
            )
        }
        if (outcome == Outcome.WIN) buzz(0, 200, 100, 200) else buzz(0, 600)
    }

    fun dismissResult() { _ui.update { it.copy(showResult = false) } }

    fun viewRun() {
        _ui.update { it.copy(showResult = false, follow = false, fitTick = it.fitTick + 1) }
    }

    fun resetGame() {
        countdownJob?.cancel(); chaseJob?.cancel(); tickerJob?.cancel()
        route.clear(); lastPt = null; startMs = 0L
        _ui.update {
            it.copy(
                phase = Phase.IDLE, chaser = null, finish = null, placingFlag = false, follow = true,
                trail = emptyList(), distM = 0.0, elapsedMs = 0L, speedKmh = 0.0, gapM = 0,
                countdown = 0, showResult = false, result = null, recenterTick = it.recenterTick + 1
            )
        }
    }

    // ---------------------------------------------------------------- haptics

    private fun buzz(vararg timings: Long) {
        try {
            val ctx = getApplication<Application>()
            val v: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION") ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            v.vibrate(VibrationEffect.createWaveform(timings, -1))
        } catch (_: Exception) {}
    }

    override fun onCleared() {
        try {
            (getApplication<Application>().getSystemService(Context.LOCATION_SERVICE) as LocationManager)
                .removeUpdates(listener)
        } catch (_: Exception) {}
        super.onCleared()
    }
}
