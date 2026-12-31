package com.wulala.demo01.foot

/** Immutable per-frame snapshot. Only values different from 1 need storage or multiplication. */
class ChannelGains private constructor(private val overrides: Map<Int, Float>) {
    val disabled: Set<Int> = overrides.filterValues { it == 0f }.keys
    val adjusted: Set<Int> = overrides.keys

    operator fun get(channel: Int): Float = overrides[channel] ?: 1f

    fun updated(channels: Collection<Int>, k: Float): ChannelGains {
        val next = overrides.toMutableMap()
        for (ch in channels) next[ch] = k
        return from(next)
    }

    internal fun encode(): Set<String> =
        overrides.mapTo(mutableSetOf()) { (ch, k) -> "$ch=$k" }

    companion object {
        val DEFAULT = ChannelGains(emptyMap())

        // Keep a full-scale unsigned 16-bit sample representable as a finite Signal.
        private fun allowed(k: Float) = k >= 0f && k <= Float.MAX_VALUE / 65536f

        fun from(overrides: Map<Int, Float>): ChannelGains {
            require(overrides.all { (ch, k) -> ch in 0..255 && allowed(k) })
            val changed = overrides.filterValues { it != 1f }
            return if (changed.isEmpty()) DEFAULT else ChannelGains(changed)
        }

        fun parse(text: String): Float? {
            val decimal = text.trim().replace(',', '.').toBigDecimalOrNull() ?: return null
            val k = decimal.toFloat()
            // A positive number below Float precision must never disable a channel.
            if (decimal.signum() < 0 || (k == 0f && decimal.signum() != 0)) return null
            return k.takeIf(::allowed)
        }

        internal fun restore(saved: Set<String>?, legacy: Set<String>): ChannelGains {
            val values = mutableMapOf<Int, Float>()
            if (saved == null) {
                for (id in legacy) id.toIntOrNull()?.takeIf { it in 0..255 }?.let { values[it] = 0f }
            } else {
                for (entry in saved) {
                    val ch = entry.substringBefore('=').toIntOrNull() ?: continue
                    if (ch !in 0..255) continue
                    values[ch] = parse(entry.substringAfter('=', "")) ?: continue
                }
            }
            return from(values)
        }
    }
}
