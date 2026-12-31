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
 * A spring that starts with the finger's own release velocity.
 *
 * [OmniSpring] describes a motion that starts at rest. That is right for a surface that appears on
 * its own, and wrong for one the user has just thrown: a drawer released at speed has to keep that
 * speed, or the hand and the screen disagree and the whole thing reads as laggy no matter how
 * short the duration is.
 *
 * This is the same damped oscillator with a non-zero initial velocity, solved in closed form:
 *
 *     x(t) = 1 - e^(-zeta*w0*t) * (cos(wd*t) - ((v0 - zeta*w0) / wd) * sin(wd*t))
 *
 * for the underdamped case, with the critically damped and overdamped solutions alongside. It is
 * evaluated on the animator's clock like [SpringInterpolator], so a call site keeps its shape: ask
 * for the spring, set it as the interpolator, set the duration to [durationMs].
 *
 * Nothing here runs per frame beyond a few floating point operations, and nothing is integrated
 * step by step, so frame timing can never change the motion.
 *
 * @param startVelocity release velocity in *travels per second*, positive towards the target. One
 * travel is the distance from the start value to the target, so the same spring reads correctly
 * whether the caller is moving 0.2 of the drawer or all of it.
 */
class OmniGestureSpring private constructor(
    private val stiffness: Float,
    private val damping: Float,
    private val mass: Float,
    val startVelocity: Float,
    val durationMs: Int,
) : Interpolator {

    private val w0: Float = sqrt(stiffness / mass)
    private val zeta: Float = damping / (2f * sqrt(stiffness * mass))
    private val wd: Float = if (zeta < 1f) w0 * sqrt(1f - zeta * zeta) else 0f

    /** Value of the motion [tMs] milliseconds after release, for a 0 -> 1 travel. */
    fun valueAt(tMs: Float): Float {
        if (tMs <= 0f) return 0f
        val t = tMs / 1000f
        return when {
            zeta < 1f -> {
                val decay = exp(-zeta * w0 * t)
                1f - decay * (cos(wd * t) - ((startVelocity - zeta * w0) / wd) * sin(wd * t))
            }

            abs(zeta - 1f) < 1e-4f -> {
                val b = startVelocity - w0
                1f + (-1f + b * t) * exp(-w0 * t)
            }

            else -> {
                val s = w0 * sqrt(zeta * zeta - 1f)
                val r1 = -zeta * w0 + s
                val r2 = -zeta * w0 - s
                val c1 = (startVelocity + r2) / (r1 - r2)
                val c2 = -1f - c1
                1f + c1 * exp(r1 * t) + c2 * exp(r2 * t)
            }
        }
    }

    override fun getInterpolation(input: Float): Float {
        if (input <= 0f) return 0f
        if (input >= 1f) return 1f
        return valueAt(input * durationMs)
    }

    /** Peak value reached, so the overshoot ceiling can be enforced before the animation starts. */
    fun peak(): Float {
        var peak = 1f
        var t = 0f
        while (t <= MAX_SCAN_MS) {
            peak = maxOf(peak, valueAt(t))
            t += 1f
        }
        return peak
    }

    private fun settleMs(): Int {
        var last = 0
        var ms = 0
        while (ms <= MAX_SCAN_MS) {
            if (abs(1f - valueAt(ms.toFloat())) > TOLERANCE) last = ms
            ms += 1
        }
        return last + FRAME_PAD_MS
    }

    companion object {
        /** Close enough to the target that a frame cannot show the difference. */
        private const val TOLERANCE = 0.004f

        /** How far the scan looks before it gives up and treats the motion as settled. */
        private const val MAX_SCAN_MS = 900f

        /** The animator ends a few milliseconds after the last frame that was visibly off. */
        private const val FRAME_PAD_MS = 8

        /** Hard ceiling on the settle, so a slow release cannot make the drawer feel stuck. */
        private const val MAX_SETTLE_MS = 620

        /** The drawer: heavy, arrives and settles. Overshoot is allowed but small and capped. */
        private const val DRAWER_STIFFNESS = 260f
        private const val DRAWER_DAMPING = 26f
        private const val DRAWER_OVERSHOOT = 0.035f

        /** The folder: lighter than the drawer, and it does not pass its target at all. */
        private const val FOLDER_STIFFNESS = 240f
        private const val FOLDER_DAMPING = 30f
        private const val FOLDER_OVERSHOOT = 0.005f

        /** Beyond this the release is a flick, and the spring is already as fast as it should be. */
        private const val MAX_START_VELOCITY = 6f

        /**
         * The app drawer settling after a gesture.
         *
         * @param startVelocity release velocity in travels per second, positive towards the target.
         */
        @JvmStatic
        fun forDrawer(startVelocity: Float): OmniGestureSpring {
            return build(
                DRAWER_STIFFNESS,
                DRAWER_DAMPING,
                1f,
                startVelocity,
                DRAWER_OVERSHOOT,
            )
        }

        /** The folder opening or closing. Taps carry no velocity, so this normally starts at rest. */
        @JvmStatic
        fun forFolder(startVelocity: Float): OmniGestureSpring {
            return build(
                FOLDER_STIFFNESS,
                FOLDER_DAMPING,
                1.15f,
                startVelocity,
                FOLDER_OVERSHOOT,
            )
        }

        /**
         * Velocity-scaled overshoot, capped: the faster the release, the further the surface passes
         * its target, up to [maxOvershoot] and never past it. The cap is applied by damping the
         * velocity rather than by clamping the value, so the motion stays a spring all the way
         * through instead of stopping dead at a wall.
         */
        private fun build(
            stiffness: Float,
            damping: Float,
            mass: Float,
            startVelocity: Float,
            maxOvershoot: Float,
        ): OmniGestureSpring {
            var velocity = startVelocity.coerceIn(-MAX_START_VELOCITY, MAX_START_VELOCITY)
            if (velocity > 0f) {
                var scale = 1f
                while (scale > 0.05f) {
                    val probe = OmniGestureSpring(stiffness, damping, mass, velocity * scale, 0)
                    if (probe.peak() - 1f <= maxOvershoot) break
                    scale *= 0.8f
                }
                velocity *= scale
            }
            val settle = OmniGestureSpring(stiffness, damping, mass, velocity, 0)
                .settleMs()
                .coerceAtMost(MAX_SETTLE_MS)
            return OmniGestureSpring(stiffness, damping, mass, velocity, settle)
        }
    }
}
