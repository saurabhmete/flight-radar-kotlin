package org.ssm.flightradar.util

import kotlin.math.*

object Geo {
    private const val EARTH_RADIUS_KM = 6371.0

    fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)

        val a = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(lat1)) *
                cos(Math.toRadians(lat2)) *
                sin(dLon / 2).pow(2)

        return 2 * EARTH_RADIUS_KM * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Initial bearing from point 1 to point 2, degrees clockwise from north in [0, 360). */
    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val f1 = Math.toRadians(lat1)
        val f2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(f2)
        val x = cos(f1) * sin(f2) - sin(f1) * cos(f2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** Angle above the horizon at which an aircraft appears (flat-earth; fine below ~100 km). */
    fun elevationDeg(distanceKm: Double, altitudeMeters: Double): Double =
        Math.toDegrees(atan2(altitudeMeters / 1000.0, distanceKm))

    /** Point reached after travelling [distanceKm] along [trackDeg]. */
    fun destination(lat: Double, lon: Double, trackDeg: Double, distanceKm: Double): Pair<Double, Double> {
        val d = distanceKm / EARTH_RADIUS_KM
        val t = Math.toRadians(trackDeg)
        val f1 = Math.toRadians(lat)
        val f2 = asin(sin(f1) * cos(d) + cos(f1) * sin(d) * cos(t))
        val dLon = atan2(sin(t) * sin(d) * cos(f1), cos(d) - sin(f1) * sin(f2))
        return Math.toDegrees(f2) to Math.toDegrees(Math.toRadians(lon) + dLon)
    }
}
