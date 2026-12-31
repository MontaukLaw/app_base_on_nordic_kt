package com.wulala.demo01.foot

import org.junit.Assert.*
import org.junit.Test

class FootJointRiseTest {
    private val map = FootNeighborhood.fromPixels(
        DoubleArray(256) { (it * 53 % 16).toDouble() },
        DoubleArray(256) { (it * 53 % 256 / 16).toDouble() },
    )

    private inner class Trial(val pad: Int = 136, maskNeighbor: Boolean = false) {
        private val layer = FootResidualCompensator(14.0, map)
        private val group = listOf(pad) + map[pad].take(2)
        private val remote = (0..255).filter { it !in group && it !in map[pad] }.take(20)
        private val mask = if (maskNeighbor) setOf(group.last()) else emptySet()
        private val valid = BooleanArray(256) { it !in mask }
        private var tick = 0

        @IgnorableReturnValue
        fun frame(level: Int, load: Int = 0, bounce: Int = 0, press: Int = 0, gap: Boolean = false): Float {
            val s = FloatArray(256)
            for (c in group) s[c] = level.toFloat()
            s[pad] += press.toFloat()
            for ((i, c) in remote.withIndex()) s[c] = (if (i < 4) load + bounce else load).toFloat()
            val raw = IntArray(256) { 1000 + s[it].toInt() }
            val original = raw.copyOf()
            layer.apply(raw, s, valid, mask, tick++ / 14.0, gap)
            assertArrayEquals(original, raw)
            return s[pad]
        }

        fun unload(history: Boolean = true, quietFrames: Int = 12) {
            repeat(8) { frame(0) }
            if (history) {
                repeat(12) { frame(2200, load = 2200) }
                frame(0)
            }
            repeat(quietFrames) { frame(500) }
            repeat(14) { frame(140, load = 2400) }
            frame(120) // the lowest reading occurs on the unload frame
        }

        fun bounce(steady: Boolean = false, gap: Boolean = false, extra: Int = 0): Float {
            repeat(5) { i ->
                val s = frame(350 + i * 16, bounce = if (steady) 500 else 500 - i * 40,
                    press = extra, gap = gap && i == 2)
                if (i == 4) return s
                assertEquals((350 + i * 16 + extra).toFloat(), s, .01f)
            }
            error("unreachable")
        }
    }

    @Test fun recognizesDelayedReturnOnEveryPhysicalPadWithoutEditingRaw() {
        for (pad in 0..255) {
            val t = Trial(pad)
            t.unload()
            assertTrue("CH$pad", t.bounce() in 80f..150f)
        }
    }

    @Test fun needsHistoryTwoNeighborsAndIndependentDecayInOneContinuousWindow() {
        for (case in 0..4) {
            val t = Trial(maskNeighbor = case == 0)
            t.unload(history = case != 1, quietFrames = if (case == 2) 91 * 14 else 12)
            assertEquals("case $case", 414f, t.bounce(steady = case == 3, gap = case == 4), .01f)
        }
    }

    @Test fun priorOffsetCannotLearnAnImmediateOrGradualRepress() {
        for (delay in listOf(0, 2, 5, 14)) for (ramp in listOf(1, 10)) {
            val t = Trial()
            val control = Trial()
            t.unload()
            control.unload()
            for (i in 0..90) {
                val level = 350 + minOf(10, i) * 16
                val echo = (500 - i * 40).coerceAtLeast(0)
                val added = 100 * (i - delay + 1).coerceIn(0, ramp) / ramp
                val quiet = control.frame(level, bounce = echo)
                val pressed = t.frame(level, bounce = echo, press = added)
                if (added == 100) assertTrue("delay=$delay ramp=$ramp tick=$i", pressed >= quiet + 75)
            }
        }
    }

    @Test fun anotherGroupEdgeCancelsPendingSubtraction() {
        val t = Trial()
        t.unload()
        t.frame(350, bounce = 500)
        repeat(10) { assertEquals(480f, t.frame(480, bounce = 640), .01f) }
    }
}
