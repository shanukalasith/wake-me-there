package lk.wakeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoTest {
    @Test
    fun colomboFortToKandyIsAbout94Km() {
        val d = Geo.distanceMeters(6.9344, 79.8500, 7.2906, 80.6337)
        assertTrue("was $d", d in 92_000.0..96_000.0)
    }

    @Test
    fun trackingGetsFasterAsYouGetCloser() {
        val far = Geo.planFor(50_000.0)
        val mid = Geo.planFor(8_000.0)
        val near = Geo.planFor(500.0)
        assertTrue(far.intervalMs > mid.intervalMs && mid.intervalMs > near.intervalMs)
        assertTrue(near.highAccuracy)
    }

    @Test
    fun fastTrainCannotSkipTheCircle() {
        // At 120 km/h (33 m/s), distance covered between fixes must be smaller than
        // the distance left before reaching the next, faster band.
        val speed = 33.4
        for (d in listOf(25_000.0, 6_000.0, 2_000.0)) {
            val travelled = speed * Geo.planFor(d).intervalMs / 1000
            assertTrue("at $d travelled $travelled", travelled < d)
        }
        // In the last band, even a 200 m circle gets at least one fix inside it.
        assertTrue(speed * Geo.planFor(100.0).intervalMs / 1000 < 200)
    }

    @Test
    fun formatsDistances() {
        assertEquals("450 m", Geo.format(450.0))
        assertEquals("1.5 km", Geo.format(1500.0))
    }
}
