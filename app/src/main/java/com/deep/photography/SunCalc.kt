package com.deep.photography

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.tan

/** Offline sun & moon maths (port of the widely used suncalc algorithm). Works with no network. */
object SunCalc {
    private const val RAD = PI / 180
    private const val DAY_MS = 86_400_000.0
    private const val J1970 = 2440588.0
    private const val J2000 = 2451545.0
    private const val E = RAD * 23.4397
    private const val J0 = 0.0009

    const val RISE = -0.833
    const val BLUE_START = -6.0
    const val GOLDEN_START = -4.0
    const val GOLDEN_END = 6.0

    private fun toJulian(ms: Long) = ms / DAY_MS - 0.5 + J1970
    private fun fromJulian(j: Double): Long? = if (j.isNaN()) null else ((j + 0.5 - J1970) * DAY_MS).toLong()
    private fun toDays(ms: Long) = toJulian(ms) - J2000
    private fun rightAscension(l: Double, b: Double) = atan2(sin(l) * cos(E) - tan(b) * sin(E), cos(l))
    private fun declination(l: Double, b: Double) = asin(sin(b) * cos(E) + cos(b) * sin(E) * sin(l))
    private fun azimuth(h: Double, phi: Double, dec: Double) = atan2(sin(h), cos(h) * sin(phi) - tan(dec) * cos(phi))
    private fun altitude(h: Double, phi: Double, dec: Double) = asin(sin(phi) * sin(dec) + cos(phi) * cos(dec) * cos(h))
    private fun siderealTime(d: Double, lw: Double) = RAD * (280.16 + 360.9856235 * d) - lw
    private fun solarMeanAnomaly(d: Double) = RAD * (357.5291 + 0.98560028 * d)
    private fun eclipticLongitude(m: Double): Double {
        val c = RAD * (1.9148 * sin(m) + 0.02 * sin(2 * m) + 0.0003 * sin(3 * m))
        return m + c + RAD * 102.9372 + PI
    }

    class Position(val altitude: Double, val bearing: Double)

    fun position(ms: Long, lat: Double, lng: Double): Position {
        val lw = RAD * -lng
        val phi = RAD * lat
        val d = toDays(ms)
        val l = eclipticLongitude(solarMeanAnomaly(d))
        val dec = declination(l, 0.0)
        val ra = rightAscension(l, 0.0)
        val h = siderealTime(d, lw) - ra
        val az = azimuth(h, phi, dec)
        return Position(altitude(h, phi, dec) / RAD, (az / RAD + 180.0 + 360.0) % 360.0)
    }

    private fun julianCycle(d: Double, lw: Double) = (d - J0 - lw / (2 * PI)).roundToLong().toDouble()
    private fun approxTransit(ht: Double, lw: Double, n: Double) = J0 + (ht + lw) / (2 * PI) + n
    private fun solarTransitJ(ds: Double, m: Double, l: Double) = J2000 + ds + 0.0053 * sin(m) - 0.0069 * sin(2 * l)
    private fun hourAngle(h: Double, phi: Double, d: Double) = acos((sin(h) - sin(phi) * sin(d)) / (cos(phi) * cos(d)))

    /** Times (epoch ms) when the sun crosses each altitude, morning (rise) and evening (set). */
    class Times(val noon: Long, val rise: Map<Double, Long?>, val set: Map<Double, Long?>)

    fun times(ms: Long, lat: Double, lng: Double): Times {
        val angles = listOf(RISE, BLUE_START, GOLDEN_START, GOLDEN_END)
        val lw = RAD * -lng
        val phi = RAD * lat
        val d = toDays(ms)
        val n = julianCycle(d, lw)
        val ds = approxTransit(0.0, lw, n)
        val m = solarMeanAnomaly(ds)
        val l = eclipticLongitude(m)
        val dec = declination(l, 0.0)
        val jNoon = solarTransitJ(ds, m, l)
        val rise = HashMap<Double, Long?>()
        val set = HashMap<Double, Long?>()
        for (a in angles) {
            val w = hourAngle(a * RAD, phi, dec)
            val jSet = solarTransitJ(approxTransit(w, lw, n), m, l)
            set[a] = fromJulian(jSet)
            rise[a] = fromJulian(jNoon - (jSet - jNoon))
        }
        return Times(fromJulian(jNoon) ?: ms, rise, set)
    }

    /** Moon altitude in degrees above the horizon (negative = below). */
    fun moonAltitude(ms: Long, lat: Double, lng: Double): Double {
        val d = toDays(ms)
        val l0 = RAD * (218.316 + 13.176396 * d)
        val m = RAD * (134.963 + 13.064993 * d)
        val f = RAD * (93.272 + 13.229350 * d)
        val l = l0 + RAD * 6.289 * sin(m)
        val b = RAD * 5.128 * sin(f)
        val h = siderealTime(d, RAD * -lng) - rightAscension(l, b)
        return altitude(h, RAD * lat, declination(l, b)) / RAD
    }

    /** Next time (within 24 h) the moon crosses the horizon, and whether it then rises. */
    fun nextMoonCross(ms: Long, lat: Double, lng: Double): Pair<Long, Boolean>? {
        var prev = moonAltitude(ms, lat, lng)
        for (i in 1..144) {
            val t = ms + i * 600_000L
            val a = moonAltitude(t, lat, lng)
            if ((prev > 0) != (a > 0)) return t to (a > 0)
            prev = a
        }
        return null
    }

    /** 0 = new moon, 0.5 = full moon. */
    fun moonPhase(ms: Long): Double {
        val p = ((toJulian(ms) - 2451550.1) / 29.530588853) % 1.0
        return if (p < 0) p + 1 else p
    }

    fun moonLit(phase: Double): Double = (1 - cos(2 * PI * phase)) / 2

    fun moonName(phase: Double): String = when {
        phase < 0.03 || phase > 0.97 -> "New moon"
        phase < 0.22 -> "Waxing crescent"
        phase < 0.28 -> "First quarter"
        phase < 0.47 -> "Waxing gibbous"
        phase < 0.53 -> "Full moon"
        phase < 0.72 -> "Waning gibbous"
        phase < 0.78 -> "Last quarter"
        else -> "Waning crescent"
    }

    fun compass(deg: Double): String {
        val names = arrayOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")
        return names[(((deg % 360 + 360) % 360) / 22.5 + 0.5).toInt() % 16]
    }

    fun phaseOf(altitude: Double): String = when {
        altitude < -6 -> "Night"
        altitude < -4 -> "Blue hour"
        altitude < 6 -> "Golden hour"
        else -> "Daylight"
    }
}
