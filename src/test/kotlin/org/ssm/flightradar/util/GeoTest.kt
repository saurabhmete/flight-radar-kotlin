package org.ssm.flightradar.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GeoTest {

    @Test
    fun `haversineKm returns near-zero for identical coordinates`() {
        val d = Geo.haversineKm(51.0, 7.0, 51.0, 7.0)
        assertTrue(d < 0.001)
    }

    @Test
    fun `haversineKm is symmetric`() {
        val a = Geo.haversineKm(51.5136, 7.4653, 52.52, 13.4050)
        val b = Geo.haversineKm(52.52, 13.4050, 51.5136, 7.4653)
        assertTrue(kotlin.math.abs(a - b) < 1e-9)
    }

    @Test
    fun `bearing points the right way`() {
        assertEquals(0.0, Geo.bearingDeg(51.0, 7.0, 52.0, 7.0), 0.01)
        assertEquals(90.0, Geo.bearingDeg(51.0, 7.0, 51.0, 7.1), 0.1)
        assertEquals(270.0, Geo.bearingDeg(51.0, 7.0, 51.0, 6.9), 0.1)
    }

    @Test
    fun `elevation is 45 degrees when as high as it is far`() {
        assertEquals(45.0, Geo.elevationDeg(10.0, 10_000.0), 1e-9)
        assertEquals(90.0, Geo.elevationDeg(0.0, 10_000.0), 1e-9)
    }

    @Test
    fun `destination inverts distance and bearing`() {
        val (lat, lon) = Geo.destination(51.0, 7.0, 60.0, 15.0)
        assertEquals(15.0, Geo.haversineKm(51.0, 7.0, lat, lon), 1e-6)
        assertEquals(60.0, Geo.bearingDeg(51.0, 7.0, lat, lon), 1e-6)
    }
}
