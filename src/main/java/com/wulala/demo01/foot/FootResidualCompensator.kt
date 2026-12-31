package com.wulala.demo01.foot

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Estimates a separate residual R in unscaled counts. We only subtract a
 * component supported by the local waveform AND independently released pads.
 * A quiet neighborhood by itself is never evidence against a light contact.
 */
internal class FootResidualCompensator(
    fps: Double,
    private val neighbors: FootNeighborhood,
) {
    private enum class Phase { IDLE, LOADED, CONFIRMING }

    private val confirmFrames = ceil(.30 * fps).toInt().coerceAtLeast(3)
    private val window = confirmFrames
    private val maxDriftStep = (7.0 / fps).toFloat()
    private val returnStep = (36.0 / fps).toFloat() // counts per frame, only during a coherent return
    private val guardDecay = (2.0 / fps).toFloat()
    private val guardFade = (1.0 - 1.0 / fps).toFloat()
    private val history = Array(window) { FloatArray(SIZE) }
    private val rawHistory = Array(window) { IntArray(SIZE) }
    private val scratch = FloatArray(window)
    private val scratchRaw = IntArray(window)
    private var head = 0
    private var filled = 0
    private var phase = Phase.IDLE
    private var strongPeak = 0
    private var massPeak = 0.0
    private var globalDrop = false
    private var jointRise = false
    private var dropTime = Double.NEGATIVE_INFINITY
    private var age = 0
    private var lastTime = Double.NEGATIVE_INFINITY
    private var mask: Set<Int> = emptySet()
    private val previous = IntArray(SIZE)
    private val before = FloatArray(SIZE)
    private val beforeRaw = IntArray(SIZE)
    private val peak = FloatArray(SIZE)
    private val lowRaw = IntArray(SIZE)
    private val atDrop = IntArray(SIZE)
    private val minimumSignal = FloatArray(SIZE)
    private val afterDrop = IntArray(SIZE)
    private val rising = BooleanArray(SIZE)
    private val releasedAt = DoubleArray(SIZE) { Double.NEGATIVE_INFINITY }
    // A broad release can be followed by a new load before the settling
    // window ends. Save the event separately from permission to subtract.
    private val strongReleaseAt = DoubleArray(SIZE) { Double.NEGATIVE_INFINITY }
    private val historicalLevel = FloatArray(SIZE)
    private val priorRelease = BooleanArray(SIZE)
    private val returning = BooleanArray(SIZE)
    private val sharpRise = BooleanArray(SIZE)
    private val inverseAt = DoubleArray(SIZE) { Double.NEGATIVE_INFINITY }
    private val follow = BooleanArray(SIZE)
    private val protectedRise = FloatArray(SIZE)
    private val jointAt = DoubleArray(SIZE) { Double.NEGATIVE_INFINITY }
    private val jointRaw = IntArray(SIZE)
    private val bouncedAt = DoubleArray(SIZE) { Double.NEGATIVE_INFINITY }
    private val lastRiseAt = DoubleArray(SIZE)
    private val projected = FloatArray(SIZE)
    private val olderRaw = Array(window) { IntArray(SIZE) }
    private val residual = FloatArray(SIZE)
    private val ceiling = FloatArray(SIZE)
    private val frozen = BooleanArray(SIZE)
    private val floorRaw = IntArray(SIZE)

    /** Called once per matrix. Only the fresh, not-yet-published Signal buffer is modified. */
    fun apply(raw: IntArray, signal: FloatArray, valid: BooleanArray, disabled: Set<Int>, now: Double, gap: Boolean) {
        val reset = disabled != mask || now - lastTime > 1.0 || now <= lastTime
        val ready = valid.indices.all { valid[it] || it in disabled }
        if (reset || gap || !ready) {
            phase = Phase.IDLE
            filled = 0
            // Drop pending decisions across every gap. Only confirmed
            // offsets and time-limited release evidence survive a short hole.
            if (reset) {
                releasedAt.fill(Double.NEGATIVE_INFINITY)
                strongReleaseAt.fill(Double.NEGATIVE_INFINITY)
                residual.fill(0f)
            }
            inverseAt.fill(Double.NEGATIVE_INFINITY)
            jointAt.fill(Double.NEGATIVE_INFINITY)
            bouncedAt.fill(Double.NEGATIVE_INFINITY)
            protectedRise.fill(0f)
            frozen.fill(true)
            mask = disabled
        }
        lastTime = now
        if (!ready) return // Regression windows not yet refilled after a gap.
        var mass = 0.0
        var strong = 0
        var drops = 0
        var rises = 0
        for (c in raw.indices) {
            if (c in disabled) continue
            mass += signal[c]
            if (signal[c] >= STRONG) strong++
            if (filled == 0) continue
            val change = raw[c] - previous[c]
            if (change <= -100) drops++
            if (change >= 100) rises++
        }

        if (phase != Phase.LOADED && strong >= MIN_LOADED) {
            phase = Phase.LOADED
            bouncedAt.fill(Double.NEGATIVE_INFINITY)
            strongPeak = 0
            massPeak = 0.0
            inverseAt.fill(Double.NEGATIVE_INFINITY)
            protectedRise.fill(0f)
            peak.fill(0f)
            raw.copyInto(lowRaw)
            // Snapshot the preceding quiet interval before accepting a loading edge.
            for (c in raw.indices) {
                priorRelease[c] = now - strongReleaseAt[c] <= MEMORY_SECONDS
                if (filled < window) before[c] = 0f
                else {
                    for (i in history.indices) {
                        scratch[i] = history[i][c]
                        scratchRaw[i] = rawHistory[i][c]
                    }
                    scratch.sort()
                    scratchRaw.sort()
                    beforeRaw[c] = scratchRaw[window / 2]
                    before[c] = scratch[window / 2]
                }
            }
        }
        if (phase == Phase.LOADED) {
            massPeak = max(massPeak, mass)
            strongPeak = max(strongPeak, strong)
            for (c in raw.indices) {
                peak[c] = max(peak[c], signal[c])
                lowRaw[c] = min(lowRaw[c], raw[c])
            }
            if (drops >= MIN_LOADED && strong <= max(2, strongPeak / 4)) {
                phase = Phase.CONFIRMING
            } else if (strong == 0) {
                phase = Phase.IDLE
            }
        }
        if (phase == Phase.CONFIRMING) {
            when {
                drops >= MIN_LOADED -> {
                    dropTime = now
                    jointRise = false
                    raw.copyInto(atDrop)
                    signal.copyInto(minimumSignal)
                    rising.fill(false)
                    sharpRise.fill(false)
                    globalDrop = mass <= massPeak * .25 && strong <= max(2, strongPeak / 4)
                    if (globalDrop) rememberRelease(signal, now)
                    age = 0
                }
                // A synchronous bounce can look exactly like a new press on
                // the first frame. Keep publishing the samples while waiting
                // for independent spatial and historical evidence. Never let
                // this exception enter the ordinary decay/rebase path.
                rises >= 4 && (age != 0 || !globalDrop) -> {
                    // A second group edge cancels all pending subtraction.
                    // Pads that already unloaded and jumped back still need
                    // protection against losing the new hold during rebase.
                    if (jointRise) {
                        for (c in raw.indices) {
                            if (c !in mask && fell(c, signal[c]) && afterDrop[c] - atDrop[c] >= 64) {
                                bouncedAt[c] = now
                            }
                        }
                    }
                    phase = Phase.IDLE
                }
                else -> {
                    age++
                    if (age == 1) {
                        raw.copyInto(afterDrop)
                        jointRise = rises >= 4
                    }
                    for (c in raw.indices) {
                        // The pre-touch dip limits R even if pressure returns within this window.
                        minimumSignal[c] = min(minimumSignal[c], signal[c])
                        if ((!jointRise || age > 1) && raw[c] - previous[c] >=
                            (if (jointRise && age == 2) 48 else 32)) sharpRise[c] = true
                        if (sharpRise[c] || raw[c] - atDrop[c] >= 48) rising[c] = true
                    }
                    if (age >= confirmFrames) {
                        if (jointRise) {
                            if (mass <= massPeak * .20) confirmJointRise(raw, signal, now)
                        } else confirm(raw, signal, now, globalDrop && mass <= massPeak * .20)
                        phase = Phase.IDLE
                    }
                }
            }
        }
        // Save unmodified data. No pad ever votes using its compensated output.
        signal.copyInto(history[head])
        for (c in raw.indices) {
            if (residual[c] > 0f) signal[c] = subtract(c, raw[c], signal[c], now)
        }
        rawHistory[head].copyInto(olderRaw[head])
        raw.copyInto(rawHistory[head])
        head = (head + 1) % window
        if (filled < window) filled++
        raw.copyInto(previous)
    }

    private fun subtract(c: Int, raw: Int, value: Float, now: Double): Float {
        val age = now - inverseAt[c]
        val following = follow[c] && age <= FOLLOW_SECONDS
        if (age <= MEMORY_SECONDS) {
            // A light touch can ride a falling residual. Freezing R alone
            // would eat that touch as the underlying material relaxes. Bound
            // subtraction by the rise seen over a short window, never by
            // the height or duration of a plateau. Clear on the next release.
            val delta = raw - previous[c]
            // Do not classify the already confirmed group return itself as
            // another touch. Start the two slope windows at confirmation.
            val sinceJoint = now - jointAt[c]
            val trend = raw - if (sinceJoint < .4) jointRaw[c] else rawHistory[head][c]
            if (following) projected[c] = min(ceiling[c], projected[c] + returnStep)
            if (delta <= -32 || trend <= -48) {
                protectedRise[c] = 0f
                if (following && frozen[c] && delta <= -48) {
                    // Only catch up to the baseline trajectory from before the
                    // touch. Its amplitude must never train a bigger offset.
                    residual[c] = minOf(value, projected[c], residual[c] - delta)
                    frozen[c] = false
                }
            } else {
                val lift = max(delta, trend)
                // A ramp can span two slope windows. Clear stale protection
                // gradually; it must not mask a later, independent light touch.
                val observed = if (lift >= 20) {
                    lastRiseAt[c] = now
                    val longer = if (age < .4) 0 else raw - if (sinceJoint < .8) jointRaw[c] else olderRaw[head][c]
                    min(320, max(lift, longer)).toFloat()
                } else 0f
                val fade = if (now - lastRiseAt[c] > FOLLOW_SECONDS) guardFade else 1f
                protectedRise[c] = max(observed, protectedRise[c] * fade - guardDecay)
                if (delta >= 32 || (age >= .4 && sinceJoint >= .55 && trend >= 48)) frozen[c] = true
            }
        } else {
            protectedRise[c] = 0f
            if (raw - floorRaw[c] >= 20 || value - residual[c] >= 20f) frozen[c] = true
        }
        if (value <= residual[c]) {
            residual[c] = value
            floorRaw[c] = raw
        } else if (!frozen[c] && phase == Phase.IDLE) {
            // A confirmed rising tail can only reach an observed historical
            // level. Never learn a new ceiling from the current light touch.
            val step = if (following) returnStep else maxDriftStep
            residual[c] = minOf(value, residual[c] + step, ceiling[c])
        }
        val deductible = min(residual[c], max(0f, value - protectedRise[c]))
        return value - deductible
    }

    private fun rememberRelease(signal: FloatArray, now: Double) {
        for (c in signal.indices) {
            if (c in mask || !fell(c, signal[c])) continue
            strongReleaseAt[c] = now
            historicalLevel[c] = signal[c]
            priorRelease[c] = false // never use the current drop to justify itself
        }
    }

    private fun fell(c: Int, value: Float) =
        peak[c] >= STRONG && peak[c] - value >= 500f && value < peak[c] * .6f

    private fun confirm(raw: IntArray, signal: FloatArray, now: Double, global: Boolean) {
        // Derive every witness from uncorrected signals before making any decision.
        for (c in signal.indices) {
            if (strongReleaseAt[c] == dropTime) {
                // When we actually get a full settling window, a steady
                // intermediate plateau is compatible with a held light touch.
                val change = raw[c] - atDrop[c]
                if (signal[c] >= 40f && change in -23..23 && signal[c] - minimumSignal[c] < 24f) {
                    strongReleaseAt[c] = Double.NEGATIVE_INFINITY
                } else {
                    historicalLevel[c] = max(historicalLevel[c], signal[c])
                }
            }
            returning[c] = global && c !in mask && priorRelease[c] &&
                now - strongReleaseAt[c] <= MEMORY_SECONDS && inverseMotion(c)
        }
        for (c in signal.indices) {
            if (c in mask) continue
            val recentlyReleased = now - releasedAt[c] <= MEMORY_SECONDS
            val fell = fell(c, signal[c])
            // A heavy load that simply settles to a held light load does
            // not establish evidence for a subsequent inverse rebound.
            if (fell && afterDrop[c] - raw[c] >= 24) releasedAt[c] = now
            if (signal[c] < 40f) continue
            // A previous load can leave a pad high, then depress it while a
            // neighboring area is loaded. Credit only the pre-existing part.
            val prior = before[c]
            val sharedReturn = returning[c] && returnsTogether(c, signal)
            val returned = sharedReturn || (recentlyReleased && inverseMotion(c))
            // A first load has no such history. Require continued decay after
            // the drop, never just a new, stable plateau below a large peak.
            val decaying = fell && !rising[c] && afterDrop[c] - raw[c] >= 32 &&
                previous[c] - raw[c] >= 3 && signal[c] <= peak[c] * .45f
            if (!sharedReturn && ((!returned && !decaying) || !independentRelease(c, signal))) continue
            // A new touch can arrive during confirmation. Never charge that
            // increment against R, even if the contact is already stable now.
            val estimate = if (returned) min(prior, minimumSignal[c]) else minimumSignal[c]
            residual[c] = max(residual[c], estimate)
            inverseAt[c] = if (sharedReturn) now else Double.NEGATIVE_INFINITY
            protectedRise[c] = 0f
            projected[c] = residual[c]
            follow[c] = sharedReturn && historicalLevel[c] > estimate && raw[c] - atDrop[c] >= 12
            ceiling[c] = if (follow[c]) historicalLevel[c] else residual[c]
            floorRaw[c] = if (returned) min(atDrop[c], raw[c]) else raw[c]
            frozen[c] = sharpRise[c] || (rising[c] && !follow[c])
        }
    }

    private fun inverseMotion(c: Int) = before[c] >= 60f &&
        beforeRaw[c] - lowRaw[c] >= 48 && atDrop[c] - lowRaw[c] >= 48

    fun recentlyBounced(c: Int, now: Double) = now - bouncedAt[c] <= MEMORY_SECONDS

    private fun confirmJointRise(raw: IntArray, signal: FloatArray, now: Double) {
        // A pressed region must independently be settling after the bounce.
        // An actual group re-press to a steady plateau does not qualify.
        var settling = 0
        for (c in raw.indices) {
            if (c in mask) continue
            if (fell(c, signal[c]) && afterDrop[c] - atDrop[c] >= 100 &&
                afterDrop[c] - raw[c] >= 32 && previous[c] > raw[c]) settling++
            // A pad already in ZERO_REBASE can witness the physical return
            // via Raw. Only a pad with pre-existing Signal can be corrected.
            returning[c] = priorRelease[c] && now - strongReleaseAt[c] <= MEMORY_SECONDS &&
                beforeRaw[c] - lowRaw[c] >= 80 && afterDrop[c] - lowRaw[c] >= 80 &&
                afterDrop[c] - atDrop[c] >= 64 && raw[c] - lowRaw[c] >= 64 &&
                peak[c] <= max(before[c], historicalLevel[c]) * 1.25f
        }
        if (settling < 2) return
        for (c in raw.indices) {
            if (c in mask) continue
            if (afterDrop[c] - atDrop[c] >= 64 && (returning[c] || fell(c, signal[c]))) {
                bouncedAt[c] = now
            }
            if (!returning[c] || !returnsTogether(c, signal, minQuiet = 2)) continue
            // Only a continuing, partial return can extend the old offset.
            // The new load cannot train either the initial amount or its cap.
            val prior = before[c]
            if (prior < 100f || historicalLevel[c] < 60f || peak[c] > prior ||
                raw[c] - afterDrop[c] < 24 || raw[c] < previous[c] - 12) continue
            val limit = min(prior, historicalLevel[c] * 1.5f)
            val initial = limit * .60f
            if (signal[c] < initial + 40f) continue
            if (initial <= residual[c]) continue
            residual[c] = initial
            projected[c] = initial
            ceiling[c] = limit
            inverseAt[c] = now
            jointAt[c] = now
            jointRaw[c] = raw[c]
            floorRaw[c] = raw[c]
            protectedRise[c] = 0f
            follow[c] = true
            frozen[c] = sharpRise[c]
        }
    }

    // A remote press can temporarily depress several already-loaded pads.
    // Require a cluster returning together and independent quiet neighbors.
    private fun returnsTogether(c: Int, signal: FloatArray, minQuiet: Int = 3): Boolean {
        var echoes = 0
        var quiet = 0
        for (other in neighbors[c]) {
            if (other in mask) continue
            if (returning[other]) echoes++
            else if (signal[other] <= 100f && !rising[other]) quiet++
        }
        return echoes >= 2 && quiet >= minQuiet
    }

    private fun independentRelease(c: Int, signal: FloatArray): Boolean {
        var usable = 0
        var quiet = 0
        var released = 0
        for (other in neighbors[c]) {
            if (other in mask) continue
            usable++
            if (signal[other] > 100f || rising[other]) continue
            quiet++
            if (peak[other] >= STRONG) released++
        }
        return usable >= 4 && released >= 2 && quiet * 2 > usable
    }

    private companion object {
        const val SIZE = 256
        const val MIN_LOADED = 8
        const val STRONG = 800f
        const val MEMORY_SECONDS = 90.0
        const val FOLLOW_SECONDS = 8.0
    }
}
