package com.wulala.demo01.foot

import org.junit.Assert.*
import org.junit.Test

class TactileCoreEngineTest {
    private class Fixture(val fps: Double = 14.0, initial: Int = 1000) {
        val engine = TactileCoreEngine(fps)
        val raw = IntArray(256) { initial }
        var tick = 0
        @IgnorableReturnValue
        fun next(gap: Boolean = false): FootSignalResult = engine.process(raw, tick++ / fps, gap)
        @IgnorableReturnValue
        fun sample(level: Int, count: Int = 1): FootSignalResult {
            raw[7] = level
            repeat(count - 1) { next() }
            return next()
        }
        init {
            repeat((2 * fps).toInt()) { assertFalse(next().calibrated) }
            assertTrue(next().valid.all { it })
        }
    }

    @Test fun noOutputDuringCalibrationAndNoReferenceSharedBetweenPads() {
        val engine = TactileCoreEngine(14.0)
        val raw = IntArray(256) { 500 + it * 210 }
        repeat(28) { i ->
            val sample = engine.process(raw, i / 14.0)
            assertFalse(sample.calibrated)
            assertTrue(sample.valid.none { it })
            assertTrue(sample.signal.all { it == 0f })
        }
        val off = engine.process(raw, 2.0)
        assertTrue(off.valid.all { it })
        assertArrayEquals(FloatArray(256) { raw[it].toFloat() }, off.baseline, 0.01f)
        val saved = raw.copyOf()
        for (i in raw.indices step 2) raw[i] += 600
        val on = engine.process(raw, 2.0 + 1.0 / 14)
        for (c in raw.indices) {
            if (c % 2 == 0) assertTrue(on.signal[c] > 550) else assertEquals(0f, on.signal[c], 0f)
        }
        assertArrayEquals(saved, off.raw)
    }

    @Test fun weakHoldSurvivesNeighboringLoadsAndPartialRelease() {
        val f = Fixture()
        f.raw[80] += 95
        repeat(20) { f.next() }
        repeat(3) {
            for (c in 0..31) f.raw[c] = 3000
            repeat(24) { assertTrue(f.next().signal[80] > 80f) }
            for (c in 0..31) f.raw[c] = 1000
            f.sample(1350)
            repeat(70) {
                val result = f.sample(1200)
                assertTrue(result.signal[7] > 180f)
                assertTrue(result.signal[80] > 80f)
            }
        }
    }

    @Test fun longHoldFreezesBaselineAndFullUnloadDoesNotLeaveAContact() {
        val f = Fixture()
        repeat(280) {
            val held = f.sample(1270)
            assertEquals(1000f, held.baseline[7], .01f)
            assertTrue(held.signal[7] >= 260f)
        }
        assertEquals(0f, f.sample(1000).signal[7], .01f)
        repeat(70) { assertEquals(0f, f.sample(1000).signal[7], 0f) }
    }

    @Test fun abruptAndGradualRepressAreDetectedDuringRecovery() {
        for (pause in listOf(0, 2, 6, 20)) {
            val f = Fixture()
            f.sample(3400, 20)
            f.sample(1000, 1 + pause)
            assertTrue(f.sample(1180).signal[7] > 140f)
            f.sample(1000, 1 + pause)
            for (i in 1..10) f.sample(1000 + i * 10)
            assertTrue("gentle re-press after $pause", f.sample(1100).signal[7] > 70f)
        }
    }

    @Test fun gapInvalidatesRegressionWithoutErasingBaselineOrLosingARepress() {
        val f = Fixture()
        f.sample(3200, 12)
        f.sample(1000)
        f.raw[7] = 1160
        f.tick += 15
        val interrupted = f.next(gap = true)
        assertTrue(interrupted.calibrated)
        assertFalse(interrupted.valid[7])
        assertEquals(1000f, interrupted.baseline[7], .01f)
        assertTrue(f.sample(1160, 5).signal[7] > 120f)
        assertEquals(0f, f.sample(1000, 3).signal[7], .01f)
    }

    @Test fun isolatedDecayingTailReleasesAndAllowsAGentleRepress() {
        val f = Fixture()
        f.sample(3400, 20)
        for (value in listOf(1450, 1270, 1190, 1140, 1110, 1095, 1090)) f.sample(value)
        assertEquals(0f, f.sample(1090, 5).signal[7], .01f)
        for (i in 1..10) f.sample(1090 + i * 10)
        assertTrue(f.sample(1190, 2).signal[7] > 70f)
    }

    @Test fun broadUnloadDoesNotEraseANewLightPressOrTriggerOnASlowReturn() {
        val f = Fixture()
        for (c in 0..31) f.raw[c] = 3400
        repeat(20) { f.next() }
        for (c in 0..31) f.raw[c] = 1000
        f.raw[8] = 850
        f.next()
        f.raw[7] = 1100
        repeat(60) {
            f.raw[8] += 4
            val result = f.next()
            assertTrue("lost press at $it", result.signal[7] > 80f)
            assertEquals("false press at $it", 0f, result.signal[8], .01f)
        }
    }

    @Test fun slowIdleMovementTracksBothWaysAndKeepsLightContactSensitive() {
        for (sign in listOf(-1, 1)) {
            val f = Fixture(initial = 2000)
            for (i in 1..300) {
                assertEquals(0f, f.sample(2000 + sign * i).signal[7], 0f)
            }
            val rest = 2000 + sign * 300
            val settled = f.sample(rest, 220)
            assertEquals(rest.toFloat(), settled.baseline[7], 3f)
            assertEquals(0f, settled.signal[7], 0f)
            assertEquals(150f, f.sample(rest + 150, 5).signal[7], 5f)
        }
    }
}
