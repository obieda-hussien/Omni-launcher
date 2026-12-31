/*
 * Copyright (C) 2026 Abdelrahman Hussein (عبدالرحمن حسين)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package app.lawnchair.animation

import android.view.animation.Interpolator
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A damped harmonic oscillator, 0 -> 1, with the analytic solution.
 *
 * This is the motion system Material moved to in the M3 Expressive update (springs replacing easing
 * plus duration), and it is what makes a transition settle instead of merely decelerating. The
 * important difference from a monotonic ease-out is that the value can pass 1 and come back: that
 * overshoot is the "modern" feel, and its size is controlled by [damping] alone.
 *
 * - Underdamped (zeta < 1): overshoots, then settles. Use for small elements.
 * - Critically/overdamped (zeta >= 1): no overshoot. Use for full-screen geometry.
 *
 * The duration is not a property of the spring; it is how long the caller lets it run. [settleMs]
 * reports the time by which the motion is within a fraction of its target, which is what a
 * transition should use as its animator duration.
 */
class OmniSpring(
    val stiffness: Float,
    val damping: Float,
    val mass: Float = 1f,
) {
    private val w0: Float = sqrt(stiffness / mass)
    val zeta: Float = damping / (2f * sqrt(stiffness * mass))

    /** Value of the motion at [tMs] milliseconds after it started, for a 0 -> 1 travel. */
    fun valueAt(tMs: Float): Float {
        if (tMs <= 0f) return 0f
        val t = tMs / 1000f
        return if (zeta < 1f) {
            val wd = w0 * sqrt(1f - zeta * zeta)
            1f - exp(-zeta * w0 * t) * (cos(wd * t) + (zeta * w0 / wd) * sin(wd * t))
        } else {
            1f - exp(-w0 * t) * (1f + w0 * t)
        }
    }

    /**
     * Milliseconds until the motion is within [fraction] of its target and stays there.
     *
     * Scanned rather than searched: a spring crosses its target repeatedly, so the error is not
     * monotonic and a binary search would return the first crossing instead of the last.
     */
    fun settleMs(fraction: Float = 0.995f): Int {
        var last = 0
        var ms = 0
        while (ms <= 2500) {
            val error = abs(1f - valueAt(ms.toFloat()))
            if (error > 1f - fraction) last = ms
            ms += 1
        }
        return last + 10
    }

    /** Peak value, so a spec can be checked against the overshoot ceiling without running it. */
    fun peak(): Float {
        if (zeta >= 1f) return 1f
        var peak = 1f
        var t = 0f
        while (t < 2000f) {
            peak = maxOf(peak, valueAt(t))
            t += 2f
        }
        return peak
    }
}

/**
 * Adapts a spring to the [Interpolator] interface the launcher's existing animators already use,
 * so a call site keeps its structure and only asks the profile for a different curve.
 *
 * The duration is the animator's, so the same spring reads correctly whether the caller runs it
 * for 250 ms (closing) or 500 ms (opening): pass the duration in and the spring is evaluated on
 * that clock.
 */
class SpringInterpolator(
    private val durationMs: Int,
    private val spring: OmniSpring,
) : Interpolator {
    override fun getInterpolation(input: Float): Float {
        return spring.valueAt(input * durationMs)
    }

    companion object {
        /** A spring curve that never overshoots, for full-screen surfaces. */
        fun screen(durationMs: Int, stiffness: Float = 280f, damping: Float = 26f): Interpolator {
            return SpringInterpolator(durationMs, OmniSpring(stiffness, damping))
        }

        /** A spring with a visible settle, for elements that may overshoot. */
        fun element(durationMs: Int, stiffness: Float = 260f, damping: Float = 14f): Interpolator {
            return SpringInterpolator(durationMs, OmniSpring(stiffness, damping))
        }
    }
}
