package com.wulala.demo01.foot

/** Physical neighbors on the insole, independent of the electrical RX/TX order. */
internal class FootNeighborhood private constructor(private val nearest: Array<IntArray>) {
    /** Shared lookup table. Callers must not mutate its rows. */
    operator fun get(channel: Int): IntArray = nearest[channel]

    companion object {
        private const val CHANNELS = 256
        private const val NEIGHBORS = 12

        fun fromPixels(x: DoubleArray, y: DoubleArray): FootNeighborhood {
            require(x.size == CHANNELS && y.size == CHANNELS)
            require(x.all { it.isFinite() } && y.all { it.isFinite() })
            val distances = DoubleArray(NEIGHBORS)
            val nearest = Array(CHANNELS) { channel ->
                val ids = IntArray(NEIGHBORS)
                distances.fill(Double.POSITIVE_INFINITY)
                // Insert in ascending channel order so equal distances favor the lower ID.
                for (other in 0 until CHANNELS) {
                    if (other == channel) continue
                    val dx = x[other] - x[channel]
                    val dy = y[other] - y[channel]
                    val distance = dx * dx + dy * dy
                    require(distance.isFinite())
                    if (distance >= distances.last()) continue
                    var index = NEIGHBORS - 1
                    while (index > 0 && distance < distances[index - 1]) {
                        distances[index] = distances[index - 1]
                        ids[index] = ids[index - 1]
                        index--
                    }
                    distances[index] = distance
                    ids[index] = other
                }
                ids
            }
            return FootNeighborhood(nearest)
        }
    }
}
