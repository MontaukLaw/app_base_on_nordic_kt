package com.wulala.demo01.foot

import org.junit.Assert.*
import org.junit.Test

class FootResidualCompensatorTest {
    // Shuffle channel IDs so adjacency on the wire cannot stand in for physical proximity.
    private val map = FootNeighborhood.fromPixels(
        DoubleArray(256) { (it * 53 % 16).toDouble() },
        DoubleArray(256) { (it * 53 % 256 / 16).toDouble() },
    )

    private inner class Fixture(val pad: Int = 170) {
        private val compensator = FootResidualCompensator(14.0, map)
        val near = map[pad].take(8)
        val remote = (0..255).filterNot { it == pad || it in map[pad] }.take(8)
        val valid = BooleanArray(256) { true }
        var disabled = emptySet<Int>()
        var tick = 0

        @IgnorableReturnValue
        fun frame(value: Int, loaded: List<Int> = emptyList(), gap: Boolean = false): Float {
            val signal = FloatArray(256)
            for (c in loaded) signal[c] = 2300f
            signal[pad] = value.toFloat()
            val raw = IntArray(256) { 1000 + signal[it].toInt() }
            val original = raw.copyOf()
            compensator.apply(raw, signal, valid, disabled, tick++ / 14.0, gap)
            assertArrayEquals(original, raw)
            return signal[pad]
        }

        fun load(group: List<Int> = near) {
            repeat(6) { frame(0) }
            repeat(12) { assertEquals(2000f, frame(2000, group), 0f) }
        }

        fun tail(): Float {
            for (level in intArrayOf(560, 470, 420, 380, 340)) frame(level)
            return frame(300)
        }
    }

    @Test fun all256PadsUsePhysicalNeighborsAndKeepUnitGainOnNewPressure() {
        repeat(256) { id ->
            val f = Fixture(id)
            f.load()
            assertEquals("CH$id", 0f, f.tail(), 0f)
            assertEquals(100f, f.frame(400), .01f)
            repeat(24) { assertEquals(100f, f.frame(400), .01f) }
            assertEquals(0f, f.frame(250), .01f)
            assertEquals(0f, f.frame(150), .01f)
            assertEquals(0f, f.frame(0), .01f)
            assertEquals(90f, f.frame(90), .01f)
        }
    }

    @Test fun remotePressureOrDisabledWitnessesCannotTriggerCompensation() {
        val f = Fixture()
        f.load(f.remote)
        assertEquals(300f, f.tail(), 0f)
        val masked = Fixture()
        masked.disabled = masked.near.toSet()
        masked.load(masked.near + masked.remote)
        assertEquals(300f, masked.tail(), 0f)
    }

    @Test fun stableLightPressureIncludingAfterHeavyPressureSurvives() {
        val f = Fixture()
        f.load()
        repeat(60) { assertEquals(100f, f.frame(100), 0f) }
        repeat(3) {
            repeat(12) { assertEquals(100f, f.frame(100, f.near), 0f) }
            repeat(20) { assertEquals(100f, f.frame(100), 0f) }
        }
    }

    @Test fun renewedLoadDuringConfirmationDoesNotBecomeResidual() {
        val f = Fixture()
        f.load()
        f.frame(450)
        f.frame(310)
        f.frame(200)
        repeat(15) { assertEquals(350f, f.frame(350), 0f) }
    }

    @Test fun heldLightPlateauIsNotLearnedEvenWhenAnotherLoadMovesThePad() {
        val f = Fixture()
        f.load()
        repeat(20) { assertEquals(230f, f.frame(230), 0f) }
        repeat(10) { assertEquals(165f, f.frame(165, f.near), 0f) }
        repeat(20) { assertEquals(230f, f.frame(230), 0f) }
    }

    @Test fun aDipWithinConfirmationProtectsImmediateLightRepress() {
        val f = Fixture()
        f.load()
        assertEquals(0f, f.tail(), 0f)
        repeat(7) { f.frame(300) }
        repeat(9) { f.frame(100, f.near) }
        f.frame(300)
        f.frame(20)
        repeat(20) { assertTrue(f.frame(120) >= 99f) }
    }

    @Test fun tactileEnginePreservesIsolatedAndRapidlyRepeatedLightHolds() {
        val engine = TactileCoreEngine(14.0, map)
        var tick = 0
        val raw = IntArray(256) { 1000 }
        fun send() = engine.process(raw, tick++ / 14.0)
        repeat(28) { assertFalse(send().calibrated) }
        val ch = 137
        raw[ch] = 1100
        repeat(8) { assertTrue(send().signal[ch] > 90f) }
        repeat(4) {
            for (c in map[ch]) raw[c] = 3000
            repeat(14) { assertTrue(send().signal[ch] > 90f) }
            for (c in map[ch]) raw[c] = 1000
            raw[ch] = 1000
            assertEquals(0f, send().signal[ch], 0f)
            raw[ch] = 1100
            repeat(20) { assertTrue(send().signal[ch] > 90f) }
        }
    }

    @Test fun inverseReboundCanOnlyDeductThePartThatPredatesTheNewTouch() {
        for (pause in listOf(0, 2, 4, 6, 15)) {
            val f = Fixture()
            f.load()
            assertEquals(0f, f.tail(), 0f)
            repeat(8) { f.frame(300) }
            repeat(10) { f.frame(100, f.near) }
            f.frame(300)
            repeat(pause) { f.frame(300) }
            // The tail rose back to its old value at unloading. A later touch adds 90.
            repeat(15) { n ->
                val signal = f.frame(390)
                assertTrue("lost press at pause=$pause sample=$n", signal >= 89f)
                if (n >= 5) assertEquals(90f, signal, 1f)
            }
        }
    }

    @Test fun gapsAndMaskChangesCancelUnconfirmedUnloads() {
        for (gap in listOf(true, false)) {
            val f = Fixture()
            f.load()
            f.frame(560)
            f.frame(470)
            if (!gap) f.disabled = setOf(f.near.first())
            f.frame(420, gap = gap)
            f.frame(380)
            f.frame(340)
            assertEquals(300f, f.frame(300), 0f)
        }
    }

    @Test fun shortDiscontinuityKeepsOnlyConfirmedOffsetAndLongPauseClearsIt() {
        val f = Fixture()
        f.load()
        assertEquals(0f, f.tail(), 0f)
        f.valid.fill(false)
        f.frame(0, gap = true)
        f.valid.fill(true)
        assertEquals(100f, f.frame(400), .01f)
        f.tick += 20
        assertEquals(400f, f.frame(400, gap = true), .01f)
    }
}
