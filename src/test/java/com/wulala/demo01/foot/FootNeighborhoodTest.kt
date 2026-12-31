package com.wulala.demo01.foot

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FootNeighborhoodTest {
    @Test fun nearestTwelveUsePhysicalDistancesAndTieBreakByChannel() {
        // Shuffle channel order on an anisotropic grid with many equal distances.
        val x = DoubleArray(256) { ((it * 53) % 16) * 3.0 }
        val y = DoubleArray(256) { ((it * 53) % 256 / 16) * 4.0 }
        val neighbors = FootNeighborhood.fromPixels(x, y)
        for (c in x.indices) {
            val expected = x.indices.filter { it != c }.sortedBy {
                val dx = x[it] - x[c]
                val dy = y[it] - y[c]
                dx * dx + dy * dy
            }.take(12).toIntArray()
            assertArrayEquals("CH$c", expected, neighbors[c])
        }
    }

    @Test fun duplicateCoordinatesExcludeSelfAndKeepDeterministicOrder() {
        val neighbors = FootNeighborhood.fromPixels(DoubleArray(256), DoubleArray(256))
        assertArrayEquals((1..12).toList().toIntArray(), neighbors[0])
        assertArrayEquals((0..11).toList().toIntArray(), neighbors[255])
    }

    @Test fun invalidGeometryIsRejected() {
        val x = DoubleArray(256)
        val short = runCatching { FootNeighborhood.fromPixels(x, DoubleArray(255)) }
        assertTrue(short.exceptionOrNull() is IllegalArgumentException)
        x[150] = Double.NaN
        val invalid = runCatching { FootNeighborhood.fromPixels(x, DoubleArray(256)) }
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
    }
}
