package com.wulala.demo01.foot

import org.junit.Assert.*
import org.junit.Test

class ChannelGainsTest {
    @Test fun defaultsAndMigration() {
        val defaults = ChannelGains.restore(null, emptySet())
        assertSame(ChannelGains.DEFAULT, defaults)
        assertTrue((0..255).all { defaults[it] == 1f })
        val migrated = ChannelGains.restore(null, setOf("150", "255", "-1", "256", "bad"))
        assertEquals(setOf(150, 255), migrated.disabled)
        assertEquals(0f, migrated[150], 0f)
        assertEquals(1f, migrated[149], 0f)
        // A saved reset must survive a restart even if a stale legacy key remains.
        assertSame(defaults, ChannelGains.restore(emptySet(), setOf("150")))
    }

    @Test fun editsAreIndependentAndRoundTripWithoutChangingThePreviousSnapshot() {
        val initial = mutableMapOf(150 to 0f)
        val original = ChannelGains.from(initial)
        initial.clear()
        val modified = original.updated(listOf(0, 255), 0.8f).updated(listOf(1), 1.4f)
        val result = ChannelGains.restore(modified.encode(), emptySet())
        assertEquals(setOf(0, 1, 150, 255), result.adjusted)
        assertEquals(setOf(150), result.disabled)
        assertEquals(0.8f, result[255], 0f)
        assertEquals(1.4f, result[1], 0f)
        assertEquals(1f, original[0], 0f)
        assertEquals(0f, original[150], 0f)
        assertEquals(emptySet<Int>(), result.updated(listOf(150), 1f).disabled)
        assertTrue(result.updated((0..255).toList(), 1f).encode().isEmpty())
    }

    @Test fun rejectInvalidCoefficientsWithoutSilentlyDisablingPoints() {
        for (text in listOf("", "-0.2", "NaN", "Infinity", "1e-500", "1e100", "1.2.3")) {
            assertNull(text, ChannelGains.parse(text))
        }
        assertEquals(0.8f, ChannelGains.parse("0,8"))
        assertEquals(0f, ChannelGains.parse("0.0"))
        val result = ChannelGains.restore(setOf("0=0.8", "1=-1", "2=NaN", "3", "4=1e-90", "256=0"), emptySet())
        assertEquals(setOf(0), result.adjusted)
        assertTrue(result.disabled.isEmpty())
    }

    @Test fun allChannelsCanHaveDifferentCoefficients() {
        val values = (0..255).associateWith { it / 100f }
        val gains = ChannelGains.restore(ChannelGains.from(values).encode(), emptySet())
        assertEquals(setOf(0), gains.disabled)
        for (i in 0..255) assertEquals(values.getValue(i), gains[i], 0f)
    }
}
