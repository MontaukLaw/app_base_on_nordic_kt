package com.wulala.demo01.foot

import org.junit.Assert.*
import org.junit.Test

/** A three-pad cluster physically separate from the next group of loaded pads. */
class FootGlobalReleaseTest {
    private val map = FootNeighborhood.fromPixels(
        DoubleArray(256) { (it % 16).toDouble() },
        DoubleArray(256) { (it / 16).toDouble() },
    )
    private val cluster = listOf(136, 137, 152)
    private val remote = (0..19).toList()

    private inner class Scenario(val disabled: Set<Int> = emptySet()) {
        private val layer = FootResidualCompensator(14.0, map)
        private var tick = 0
        private val valid = BooleanArray(256) { true }

        @IgnorableReturnValue
        fun send(level: Int, group: Int = 0, extra: Int = 0, gap: Boolean = false): Float {
            val signal = FloatArray(256)
            for (pad in cluster) signal[pad] = level.toFloat()
            signal[cluster.first()] += extra.toFloat()
            for (pad in remote) signal[pad] = group.toFloat()
            val raw = IntArray(256) { 1000 + signal[it].toInt() }
            layer.apply(raw, signal, valid, disabled, tick++ / 14.0, gap)
            return signal[cluster.first()]
        }

        fun history(seconds: Int, steadyPlateau: Boolean = false) {
            repeat(8) { send(0) }
            repeat(14) { send(2500, group = 2500) }
            send(if (steadyPlateau) 320 else 0)
            repeat(seconds * 14) { send(320) }
        }

        fun remoteLoad() {
            repeat(10) { send(80, group = 2400) }
            send(320)
        }
    }

    @Test fun remoteReleaseRecognizesEarlierPressureUpToNinetySeconds() {
        for (delay in listOf(20, 88, 91)) {
            val s = Scenario()
            s.history(delay)
            s.remoteLoad()
            repeat(4) { assertEquals(320f, s.send(320), .01f) }
            assertEquals("delay=$delay", if (delay < 90) 0f else 320f, s.send(320), .01f)
        }
    }

    @Test fun noRemoteCorrectionForSteadyLightContactOrMissingWitnesses() {
        val plateau = Scenario()
        plateau.history(20, steadyPlateau = true)
        plateau.remoteLoad()
        repeat(12) { assertEquals(320f, plateau.send(320), .01f) }
        val masked = Scenario(setOf(cluster.last()))
        masked.history(20)
        masked.remoteLoad()
        repeat(12) { assertEquals(320f, masked.send(320), .01f) }
        val isolated = Scenario()
        isolated.history(20)
        repeat(12) { isolated.send(320, group = 2500) }
        repeat(12) { assertEquals(320f, isolated.send(320), .01f) }
    }

    @Test fun disconnectDuringConfirmationDoesNotInventARelease() {
        val s = Scenario()
        s.history(20)
        s.remoteLoad()
        s.send(320, gap = true)
        repeat(8) { assertEquals(320f, s.send(320), .01f) }
    }

    @Test fun rechargeNeverConsumesAnImmediateTouchOrAFiveSecondHold() {
        for (delay in listOf(0, 2, 5, 15)) for (ramp in listOf(1, 10)) {
            val s = Scenario()
            s.history(20)
            s.remoteLoad()
            repeat(delay) { s.send(320) }
            for (i in 1..ramp) s.send(320, extra = 100 * i / ramp)
            repeat(70) { i ->
                val tail = (320 - i * 3).coerceAtLeast(0)
                assertTrue("delay=$delay ramp=$ramp tick=$i", s.send(tail, extra = 100) > 0f)
            }
            assertEquals(0f, s.send(110), .01f)
            assertEquals(0f, s.send(0), .01f)
        }
    }
}
