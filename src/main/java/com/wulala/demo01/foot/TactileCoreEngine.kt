package com.wulala.demo01.foot

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Insole adaptation of MontaukLaw/tactile_core (6425828), tc_state / tc_baseline.
 * Each pad owns its baseline. Spatial evidence is evaluated only after the
 * full matrix is available and never feeds back into the raw measurement.
 */
internal class TactileCoreEngine(fps: Double, neighborhood: FootNeighborhood? = null) {
    private val timing = Timing(fps)
    private val residual = neighborhood?.let { FootResidualCompensator(fps, it) }
    private val pads = Array(256) { Pad(timing) }
    private val calibration = Array(timing.frames(2.0)) { IntArray(pads.size) }
    private var collected = 0
    private var ready = false

    private var sweepAge = Int.MAX_VALUE
    private val previous = IntArray(256)
    private var excluded: Set<Int> = emptySet()

    fun process(
        raw: IntArray, time: Double, gap: Boolean = false, disabled: Set<Int> = emptySet(),
    ): FootSignalResult {
        require(raw.size == pads.size)
        if (!ready && gap) collected = 0
        val baseline = FloatArray(pads.size)
        val signal = FloatArray(pads.size)
        val valid = BooleanArray(pads.size)
        val states = IntArray(pads.size)
        if (collected < calibration.size) {
            raw.copyInto(calibration[collected++])
            if (collected == calibration.size) {
                for (i in pads.indices) pads[i].calibrate(calibration, i)
            }
        } else {
            // A broad unload is only a timing cue. A pad needs its own
            // unloading evidence; the cue never mutes an entire region.
            var drops = 0
            var rises = 0
            if (!ready || gap || disabled != excluded) {
                sweepAge = Int.MAX_VALUE
                excluded = disabled
            } else {
                for (i in pads.indices) {
                    val step = raw[i] - previous[i]
                    if (abs(step) < 100 || i in disabled) continue
                    if (step < 0) drops++ else rises++
                }
                sweepAge = when {
                    drops >= 8 -> 0
                    rises >= 4 -> Int.MAX_VALUE
                    sweepAge < Int.MAX_VALUE -> sweepAge + 1
                    else -> sweepAge
                }
            }
            raw.copyInto(previous)
            ready = true
            for (i in pads.indices) {
                val pad = pads[i]
                val bounced = !gap && sweepAge != 0 && residual?.recentlyBounced(i, time) == true
                pad.advance(raw[i].toDouble(), time, gap, sweepAge, bounced)
                states[i] = pad.state.ordinal
                valid[i] = pad.valid
                if (pad.valid) signal[i] = pad.signal.toFloat()
            }
            residual?.apply(raw, signal, valid, disabled, time, gap)
            // Ambiguous weak contact is output-only. It cannot vote in a
            // neighborhood, train a baseline, or trigger the next release.
            for (i in pads.indices) {
                if (valid[i] && pads[i].recoverySignal > 0 && residual?.recentlyBounced(i, time) == true) {
                    signal[i] = max(signal[i], pads[i].recoverySignal.toFloat())
                }
            }
        }
        for (i in pads.indices) baseline[i] = pads[i].baseline.toFloat()
        return FootSignalResult(raw.copyOf(), baseline, signal, valid, states, ready)
    }

    // Convert the reference PAD preset's per-sample coefficients to the same
    // physical time constants. At 14 Hz even normal samples are >50 ms apart.
    private class Timing(val fps: Double) {
        fun frames(seconds: Double) = ceil(fps * seconds).toInt().coerceAtLeast(1)
        private fun alpha(q16: Int) = 1.0 - (1.0 - q16 / 65536.0).pow(146.0 / fps)
        val idle = alpha(132)
        val recover = alpha(1311)
        val rebase = alpha(3277)
        val rise = alpha(49152)
        val fall = alpha(16384)
        val recoveryFade = .5.pow(1.0 / (3.0 * fps))
        val stableFrames = frames(80.0 / 146)
        val confirmDown = frames(0.1)
        val confirmDecay = max(4, frames(.25))
        val confirmIdle = frames(0.3)
        val confirmStable = frames(0.2)
        val quietAfterDrop = frames(.30)
        val decayWindow = frames(.65)
        val restFrames = frames(4.0)
        val onsetSize = max(5, frames(.30))
        val fastSize = max(3, frames(0.10))
        val slowSize = max(onsetSize, fps.roundToInt())
    }

    enum class State { IDLE, RISING, HOLD, FALLING, SLOW_BACK, ZERO_REBASE, FLOATING }
    private enum class Phase { IDLE, FROZEN, WAIT_STABLE, RECOVER, IDLE_DOWN_RECOVER, ZERO_REBASE }

    /** Regression on equally spaced real samples, in counts per second. */
    private class History(private val timing: Timing) {
        private val ring = DoubleArray(timing.slowSize)
        private var head = 0
        private var count = 0
        val valid get() = count >= timing.fastSize

        fun clear() { head = 0; count = 0 }

        fun add(raw: Double) {
            ring[head] = raw
            head = (head + 1) % ring.size
            if (count < ring.size) count++
        }

        fun slope(size: Int): Double {
            if (count < size) return Double.NaN
            var sum = 0.0
            var index = (head + ring.size - size) % ring.size
            for (i in 0 until size) {
                sum += ring[index] * (2 * i - size + 1)
                if (++index == ring.size) index = 0
            }
            return 6.0 * sum * timing.fps / (size * (size * size - 1))
        }
    }

    private class Pad(private val timing: Timing) {
        private val history = History(timing)
        var baseline = 0.0
            private set
        var signal = 0.0
            private set
        var state = State.IDLE
            private set
        val valid get() = history.valid
        private var phase = Phase.IDLE
        private var previous = 0.0
        private var zero = 0.0
        private var noise = 1.0
        private var on = 0.0
        private var off = 0.0
        private var fast = 0.0
        private var slow = 0.0
        private var peak = 0.0
        private var low = 0.0
        private var entered = 0.0
        private var activated = 0.0
        private var releaseUntil = Double.NEGATIVE_INFINITY
        private var stable = 0
        private var quiet = 0
        private var pendingRise = false
        private var fallingFrames = 0
        private var lastRelease = Double.NEGATIVE_INFINITY
        private var priorStep = 0.0
        private var beforeGap: Double? = null
        private var restFrames = 0
        private var recentHigh = 0.0
        private var highAt = Double.NEGATIVE_INFINITY
        private var lastDrop = Double.NEGATIVE_INFINITY
        private var afterDrop = 0.0
        private var driftCandidate = false
        private var recoveryTrend = 0.0
        private var recoveryError = 0.0
        private var priorTail = 0.0
        var recoverySignal = 0.0
            private set

        fun calibrate(frames: Array<IntArray>, channel: Int) {
            history.clear()
            var sum = 0.0
            var squareSum = 0.0
            var cross = 0.0
            val n = frames.size
            for (i in frames.indices) {
                val x = frames[i][channel].toDouble()
                sum += x
                squareSum += x * x
                cross += (2 * i - n + 1) * x
                history.add(x)
            }
            // Estimate stationary noise after removing the linear drift of
            // this pad. An unusually noisy pad must not invalidate the other 255.
            val mean = sum / n
            val slope = 6 * cross / (n * (n * n - 1))
            val variance = squareSum / n - mean * mean - slope * slope * (n * n - 1) / 12
            noise = sqrt(max(0.0, variance)).coerceIn(1.0, 10.0)
            off = max(8.0, 2.0 * noise)
            on = max(16.0, 3 * noise + (slope / timing.idle).coerceIn(0.0, 12.0))
            previous = frames.last()[channel].toDouble()
            zero = mean + slope * (n - 1) * .5
            baseline = zero
        }

        fun advance(raw: Double, now: Double, gap: Boolean, sweepAge: Int, bounced: Boolean) {
            val delta = raw - previous
            val previousState = state
            val priorRaw = previous
            if (!bounced || delta <= -36 || raw - zero <= off) recoverySignal = 0.0
            previous = raw
            if (gap) {
                priorTail = 0.0
                history.clear()
                restFrames = 0
                quiet = 0
                stable = 0
                pendingRise = false
                releaseUntil = Double.NEGATIVE_INFINITY
                entered = now
                activated = now
                fallingFrames = 0
                priorStep = 0.0
                beforeGap = raw - delta
                low = min(low, raw)
                driftCandidate = false
                lastDrop = Double.NEGATIVE_INFINITY
                highAt = Double.NEGATIVE_INFINITY
                recoveryError = 0.0
            }
            history.add(raw)
            if (!valid) return
            fast = history.slope(timing.fastSize)
            slow = history.slope(timing.slowSize)
            val pressure = max(0.0, raw - baseline)
            fallingFrames = if (delta < -noise) fallingFrames + 1 else 0
            val acrossGap = beforeGap?.let { raw - it >= max(on, 40.0) } == true
            beforeGap = null
            val step = max(delta, priorStep)
            priorStep = delta
            if (raw >= recentHigh || now - highAt > 3.0) {
                recentHigh = raw
                highAt = now
            }
            if (delta <= -100) lastDrop = now
            if (sweepAge == 0) {
                afterDrop = raw
                driftCandidate = now - lastDrop < 3.0 && recentHigh - raw >= 250.0 &&
                    (raw <= zero + off || pressure <= off)
            }
            if (sweepAge == 1) afterDrop = raw
            if (delta > on && sweepAge > 0) driftCandidate = false
            if (sweepAge == timing.quietAfterDrop && (now - lastDrop <= 3.0 || raw < zero - 4 * on)) {
                // A stable light plateau does not count as a decaying tail.
                val declining = afterDrop - raw >= max(15.0, 3 * noise) &&
                    recentHigh - raw >= 350 && fast < -16 && delta <= noise
                val undershoot = raw < zero - 4 * on && baseline < zero - 4 * on
                if (declining || undershoot || (driftCandidate && raw <= zero + on)) {
                    startRecovery(raw, now, rebuild = true)
                }
            }
            // Some loaded pads briefly rise at the unload edge and only then
            // begin to decay. Require a local, sustained second descent.
            if (sweepAge in (timing.quietAfterDrop + 1)..timing.decayWindow &&
                fallingFrames >= 3 && now - lastDrop < 1.0 && recentHigh - raw > 500 &&
                raw - zero < (recentHigh - zero) * .45 && fast < -300.0 &&
                (state == State.FALLING || state == State.FLOATING)
            ) startRecovery(raw, now, rebuild = true)
            when (state) {
                State.IDLE -> {
                    // Start on a real loading edge, not on a slow return from an undershoot.
                    val recovering = now - lastRelease < 3.0
                    val sustained = fast >= 50 && history.slope(timing.onsetSize) >=
                        max(if (recovering) 100.0 else 60.0, noise * 20)
                    val rising = step >= max(24.0, on) || sustained
                    if (pressure >= on && (pendingRise || acrossGap || rising)) {
                        // A large edge is decisive at 14 Hz. Confirm weak edges
                        // on the next sample without absorbing them into baseline.
                        if (pendingRise || pressure >= max(64.0, 3 * on)) activate(pressure, now)
                        else pendingRise = true
                    } else pendingRise = false
                }
                State.SLOW_BACK, State.ZERO_REBASE -> recover(raw, pressure, delta, now, acrossGap, bounced)
                else -> trackContact(raw, pressure, now)
            }
            trackBaseline(raw, delta)
            // Update the measurement reference only at confirmed rest. A deep
            // undershoot during release is not a new zero for the next press.
            val atRest = state == State.IDLE && !pendingRise && abs(raw - baseline) <= off &&
                abs(slow) <= max(4.0, noise * 2)
            restFrames = if (atRest) restFrames + 1 else 0
            if (restFrames >= timing.restFrames) zero = baseline
            if (state == State.IDLE || state == State.SLOW_BACK || state == State.ZERO_REBASE) {
                // The adaptive baseline can still be high when Raw drifts
                // across it without an unloading edge. Keep a bounded part of
                // the measured excess over the last quiet zero during handoff.
                if (bounced && signal > 0 && baseline - zero > 40 && delta > -36) {
                    recoverySignal = min(signal, reserve(max(0.0, raw - zero)))
                }
                recoverySignal = min(recoverySignal * timing.recoveryFade, reserve(max(0.0, raw - zero)))
                if (recoverySignal <= off) recoverySignal = 0.0
                priorTail = 0.0
                signal = 0.0
            } else {
                if (bounced && state == State.RISING && baseline - zero > 40) {
                    // A touch on a raised, already quiet baseline must not
                    // reactivate the entire preceding tail as new pressure.
                    val trough = when (previousState) {
                        State.IDLE -> priorRaw
                        State.ZERO_REBASE, State.SLOW_BACK -> low
                        else -> zero
                    }
                    // Keep the part already visible before reactivation.
                    priorTail = max(priorTail, min(baseline, trough) - zero - recoverySignal)
                }
                recoverySignal = 0.0
                val measured = max(0.0, raw - zero)
                // Use the same measured reserve on both sides of the state
                // change, so a light touch cannot lower the displayed value.
                val target = max(measured - priorTail, reserve(measured))
                signal += (target - signal) * if (target > signal) timing.rise else timing.fall
                if (signal < 8.0) signal = 0.0
            }
        }

        private fun reserve(measured: Double) = min(120.0, measured * .30)

        private fun transition(next: State, now: Double) {
            if (next == state) return
            if (next == State.SLOW_BACK || next == State.ZERO_REBASE) lastRelease = now
            state = next
            entered = now
            quiet = 0
            pendingRise = false
        }

        private fun activate(pressure: Double, now: Double) {
            transition(State.RISING, now)
            peak = pressure
            activated = now
            releaseUntil = Double.NEGATIVE_INFINITY
        }

        // The small-load release limit tapers continuously to the large-load
        // limit by 4x the 64-count normalization floor (tc_release_percent).
        private fun releaseRatio(small: Double, weak: Double, large: Double): Double =
            if (peak < 64) small + (weak - small) * (64 - peak) / 64
            else large + (small - large) * max(0.0, 256 - peak) / 192

        private fun trackContact(raw: Double, pressure: Double, now: Double) {
            peak = max(peak, pressure)
            val scale = max(peak, max(64.0, 10 * noise))
            val k = fast / scale
            val slowK = slow / scale
            val small = peak <= 64.0
            val age = now - activated
            val dropped = peak - pressure >= 2 * noise
            val armed = age >= 0.3 || peak >= 256.0
            if (k >= .20 || !dropped) releaseUntil = Double.NEGATIVE_INFINITY
            if (armed && dropped && k <= (if (small) -.30 else -3.0)) releaseUntil = now + .30

            val fastDrop = fast <= -16 && k <= -3.0 && pressure <= peak * releaseRatio(.50, .65, .0)
            val released = now <= releaseUntil && pressure <= peak * releaseRatio(.35, .50, .0)
            val tail = peak >= 256 && now <= releaseUntil && pressure <= min(on, peak * .15) &&
                fallingFrames >= 2
            // For an isolated pad require continued decay *after* the abrupt
            // unloading edge. A single drop to a light plateau is insufficient.
            if (peak >= 500 && now <= releaseUntil && pressure <= peak * .15 &&
                fallingFrames >= timing.confirmDecay && fast < -max(100.0, 12 * noise)
            ) {
                startRecovery(raw, now, rebuild = true)
                return
            }
            if (tail || (pressure <= off && (fast < 0 || signal <= off)) ||
                (armed && dropped && (fastDrop || released))
            ) {
                startRecovery(raw, now, rebuild = false)
                return
            }
            val steady = abs(k) <= .15 && (!slowK.isFinite() || abs(slowK) <= .05)
            // A small percentage of a heavy peak can still be a real light
            // contact. Bound the passive tail in absolute counts as well.
            val settled = armed && dropped && steady &&
                pressure <= min(on, peak * releaseRatio(.35, .50, .15))
            quiet = if (pressure <= off || settled) quiet + 1 else 0
            if (quiet >= timing.confirmIdle) {
                if (pressure <= off) transition(State.IDLE, now)
                else startRecovery(raw, now, rebuild = true)
                return
            }
            when {
                state == State.FLOATING && k in -1.0..0.30 -> return
                k >= .20 -> transition(State.RISING, now)
                k <= -.30 || slowK <= -.08 -> transition(State.FALLING, now)
                age >= (if (small) .05 else 1.0) && abs(k) <= .15 &&
                    (!slowK.isFinite() || abs(slowK) <= .10) -> transition(State.FLOATING, now)
                steady -> transition(State.HOLD, now)
            }
        }

        private fun startRecovery(raw: Double, now: Double, rebuild: Boolean) {
            low = raw
            recoveryTrend = max(0.0, fast / timing.fps)
            recoveryError = 0.0
            transition(if (rebuild) State.ZERO_REBASE else State.SLOW_BACK, now)
        }

        private fun recover(raw: Double, pressure: Double, delta: Double, now: Double, acrossGap: Boolean, bounced: Boolean) {
            low = min(low, raw)
            val rebuilding = state == State.ZERO_REBASE
            val renewed = raw - low >= on && pressure >= on
            // A gentle re-press can consist of many sub-threshold steps.
            // Integrate the excess above the recent positive drift, not the
            // raw distance to a trough several seconds old.
            recoveryError = max(0.0, recoveryError + delta - recoveryTrend)
            recoveryTrend = max(0.0, recoveryTrend + (delta - recoveryTrend) / timing.fps)
            val edge = delta >= max(40.0, on) ||
                (recoveryError >= on && fast >= 100.0 &&
                    (!rebuilding || history.slope(timing.onsetSize) >= max(110.0, noise * 25)))
            // A fast rebase can follow a gentle ramp so closely that its
            // instantaneous pressure never reaches the normal on threshold.
            val gentle = bounced && rebuilding && baseline - zero > 40 &&
                recoveryError > max(30.0, 6 * noise) && raw - low >= 36 &&
                history.slope(timing.onsetSize) > 75.0
            if (gentle || (renewed && (edge || acrossGap))) {
                if (rebuilding) baseline = max(baseline, low)
                activate(max(0.0, raw - baseline), now)
                return
            }
            val settled = abs(raw - baseline) <= off && abs(fast) <= max(10.0, noise * timing.fps) &&
                (!rebuilding || (now - entered >= 1.0 && abs(slow) <= max(2.0, noise)))
            quiet = if (settled) quiet + 1 else 0
            if (quiet >= timing.confirmStable) transition(State.IDLE, now)
            else if (!rebuilding && now - entered >= 1.0) transition(State.ZERO_REBASE, now)
        }

        private fun trackBaseline(raw: Double, delta: Double) {
            val calmStep = max(2.0, noise * 2)
            if (state == State.ZERO_REBASE) {
                phase = Phase.ZERO_REBASE
                stable = 0
                if (delta <= calmStep || (delta < on && fast < on * timing.fps)) {
                    baseline += (raw - baseline) * timing.rebase
                }
                return
            }
            if (state != State.IDLE) {
                phase = Phase.FROZEN
                stable = 0
                return
            }
            if (pendingRise) return
            if (phase == Phase.ZERO_REBASE) phase = Phase.IDLE
            if (phase == Phase.FROZEN) phase = Phase.WAIT_STABLE
            val error = raw - baseline
            when (phase) {
                Phase.WAIT_STABLE -> {
                    stable = if (abs(delta) <= calmStep) stable + 1 else 0
                    if (stable >= timing.stableFrames) {
                        phase = Phase.RECOVER
                        stable = 0
                    }
                    return
                }
                Phase.RECOVER -> {
                    baseline += error * timing.recover
                    if (abs(error) <= noise) phase = Phase.IDLE
                    return
                }
                Phase.IDLE_DOWN_RECOVER -> if (error >= -noise) phase = Phase.IDLE
                else -> Unit
            }
            if (phase == Phase.IDLE) {
                stable = if (error < -off) stable + 1 else 0
                if (stable >= timing.confirmDown) {
                    phase = Phase.IDLE_DOWN_RECOVER
                    stable = 0
                }
            }
            baseline += error * if (phase == Phase.IDLE_DOWN_RECOVER) timing.recover else timing.idle
        }
    }
}
