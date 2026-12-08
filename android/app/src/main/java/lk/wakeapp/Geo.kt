package lk.wakeapp

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object Geo {
    private const val EARTH_RADIUS_M = 6_371_000.0

    /** Great-circle distance in metres. */
    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return EARTH_RADIUS_M * 2 * atan2(sqrt(a), sqrt(1 - a))
    }

    /**
     * How often to ask for a GPS fix, given how far we are from the alarm circle.
     * Far away -> rare, low-power fixes. Close -> frequent, precise fixes.
     * Tuned so that even a fast train (~100 km/h) can't skip past the circle.
     */
    data class Plan(val intervalMs: Long, val highAccuracy: Boolean)

    fun planFor(distanceToCircleM: Double): Plan = when {
        distanceToCircleM > 20_000 -> Plan(60_000, false)
        distanceToCircleM > 5_000 -> Plan(20_000, true)
        distanceToCircleM > 1_500 -> Plan(8_000, true)
        else -> Plan(3_000, true)
    }

    fun format(meters: Double): String =
        if (meters >= 1000) String.format("%.1f km", meters / 1000) else "${meters.roundToInt()} m"
}
